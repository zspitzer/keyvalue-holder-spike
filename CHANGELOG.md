# Changelog

What changed in this spike's **behaviour**, newest first — the model, the gates, and the cells. Commit messages carry the
"because"; this file carries the "so what", so a reader can tell whether a capture in `test-output/` is still valid against
the tree in front of them.

Two rules for reading it:

- **A capture is only valid for the tree that produced it.** Every row below that changes a measured path says which
  captures it invalidates. If a capture is older than the change, re-run rather than reuse.
- **The gates gate the gates.** `verify.bat` and the jcstress arms exist because a model that compiles and a model that is
  correct are different claims. A green `verify` after a change that skipped it is not evidence.

---

## Unreleased — 2026-12-08

### The gate could not read a JMH capture, so three rounds of measurements were thrown away

`measured_rows()` in `ci/gate.sh` decided whether a capture grid was complete by matching
`^(ShapeBench|PopulateBench|ScanBench|FootprintBench)\.<method> ` at the start of a line. JMH does not print that.
It prints `Result "bench.ShapeBench.deleteChm":`, the score on the **next** line, and `size` in the
`# Parameters:` block **above** it. The pattern therefore matched nothing, for every gate on every bench class, and
`measured_rows()` returned `0` unconditionally.

**What that cost, measured:** r66's six footprint legs and r68's four delete legs all failed with
`measured 0 cell/size rows`, and every one of those captures was complete. r68's shard0 holds 18 result rows where
the gate said 0; r66's footprint capture holds 16 where the gate said 0. **Ten legs of real data across two rounds
were discarded on a validator bug**, and the data survived only because `perf.yml` sets `fail-fast: false` and
uploads on failure. Anything between r66 and now that passed a grid check passed it blind.

**Replaced with a state machine, not a regex.** `measured_pairs()` walks the three lines a JMH result occupies and
emits `cell size`; `measured_rows()` counts it. Verified against the real artifacts: r68's four shards read
18/18/18/9 and r66's footprint reads 16/16 — the exact numbers the old code called missing.

**The failure path now names the problem instead of a number.**

- A **pre-flight** runs before any fork: the jar must exist, and `java -jar $JAR -l` (0.2s) is checked against the
  cell filter so a typo names itself rather than surfacing as a short grid seven minutes later.
- A short grid lists each **`missing row: <cell> size=<n>`** rather than `measured 59, expected 63`.
- **NUL padding** is the truncation test, not a progress percentage. A killed capture carries sparse holes — the
  r68 file had 40,824 NUL bytes, 20% of its length — and a healthy 63-row `delete` run ends at 98.41%, so no
  percentage threshold separates "dead `@Setup`" from "process killed". The two have different fixes; r68 and r70
  are the two sides of that line.

**Invalidates:** nothing measured. Every capture in `test-output/` predates this and is still valid *as data* —
the bug was in reading them. **Invalidates the failure verdicts**, not the numbers: r66 footprint and r68 delete
are re-readable from their artifacts with the fixed parser.

### Cross-arch delete numbers, CI round 70

The 0.77-1.35x recorded for `DeleteBench` is against the shipped unlink, measured on one Windows box with the delete
index at 1/13/50 in a 5-50 slot scope. Round 70 prices the same delete against a plain `LinkedHashMap` **in the same
capture**, on four CI hosts, at every size from 5 to 100: unbound **1.09-3.64x**, bound **1.27-6.45x**.
Table and caveats in [RESULTS.md](RESULTS.md#cross-arch--jdk--ci-round-70).

The two agree on direction and disagree on magnitude, and the disagreement is not resolved here. `DeleteBench`
sweeps the delete *index* at a fixed size, which is the variable the shift model turns on; `ShapeBench` sweeps
size with an index drawn from the key pool. They measure different slices of the same space. Neither supersedes
the other, and neither is a shipping verdict on its own.


### `compactShifted` — the two shift bodies collapse into one

The unbound `compact( Holder, int )` and `removeBound`'s synced inline shift were two copies of the same algorithm,
kept in step by a javadoc convention that had already failed once (the spike got the hygiene, `lucee8/core` did not).

Collapsed into one `compactShifted( Holder, int, boolean )`. The `synced` flag controls the epoch/fence/release-store
bookkeeping; the shared body — `ARRAYCOPY_TAIL` gate, both `arraycopy` calls, the scalar fallback, the tail clear —
exists once. Both call sites in `removeBound` pass the constant, so the JIT folds the branch per site.

**Measured: the branch costs nothing.** `DeleteBench` grid, `-f 3 -wi 3 -i 3 -w 500ms -r 500ms`, 4 arms × 12 cells,
baseline `delete-grid-unbound-v2.json` vs collapsed `delete-grid-collapsed.json`:

| arm | mean delta | verdict |
| --- | ---: | --- |
| `removeUnbound` | +0.3 ns | noise — mean \|σ\| = 1.5, no cell clears 2σ consistently |
| `removeBound` | +1.3 ns | all within 1σ combined error |
| `removeWrappedUnbound` (control) | +1.6 ns | not touched by the collapse — harness noise |
| `removeWrapped` (control) | +1.1 ns | same |

The controls moved by about the same amount as the real arms. The spec's option 3 (accept the branch) wins:
under 1 ns at n≤50, next to a 50-slot `arraycopy`.

**Invalidates:** `delete-grid-collapsed.json` supersedes `delete-grid-unbound-v2.json` as the current baseline.
Capture: `test-output/delete-grid-collapsed.{json,txt}`.


### `DeleteBench`: an unbound arm, and one `@Group` per arm

Every cell this bench ever measured called `bind()` in its refill, so the whole delete grid priced the **synced** lane —
the epoch-fenced inline twin in `removeBound`. That is not the lane the drain runs. `UDFImpl.resolveValues` deletes from
a `values` struct that is born transient and never published, i.e. the plain-store `compact` path, which was **9.9% of the
kvonly2 args recording** and had no benchmark at all.

Two arms added: `removeUnbound` (holder filled, never bound) and `removeWrappedUnbound` (the array shape, also never bound).

**The setup was rebuilt because the first version's numbers were unusable.** One shared `@Setup( Level.Invocation )` built
all four structures, so every cell in every arm reported `gc.alloc.rate.norm` = **8280 B/op** — the measured region
allocated all four whatever the arm was. There is now one `@Group` per arm, so allocation is per-arm and distinct:
bound 368, unbound 368, wrapped 1056, wrappedUnbound 176 B/op. That `wrapped` allocates 6× `wrappedUnbound` is `bind()`'s
`LinkedHashMap` + `synchronizedMap` construction per invocation — it was invisible while everything reported one number.

**Results:** `test-output/delete-grid-unbound-v2.json` (the first run, `delete-grid-unbound.json`, is contaminated — do
not quote it). Headlines:

- **The fence cost is ~16 ns, flat across all 12 cells** (13.8–17.0). That is what the synced lane pays and the drain does not.
- **The `wrappedUnbound` control does not work.** `MapArr` has no `arraycopy` tail path on remove — it always shifts an
  interleaved pair array scalar-ly, while the holder `arraycopy`s a dense `long[]` + dense `Object[]` above
  `ARRAYCOPY_TAIL`. It is a different algorithm, not a different layout, so the ratio inverts at n≥30 and the holder
  wins 1.2–1.7×. `MapArr` models neither shipping (`LinkedHashMap` unlink) nor a competent array delete.
- **Against the shipped unlink the unbound holder is 0.77–1.35×** — a wash at small n, 1.35× worse at n=50 idx=1, better
  once the delete index passes ~40% of the scope.
- **`ARRAYCOPY_TAIL` is load-bearing on delete**, not just on put. It is what holds parity at n≥30.

This invalidates the delete rows in `delete-grid*.json` **for the unbound lane only** — those captures remain the synced
lane's numbers and are still valid as such, but they are not what the drain pays.

### Remove lane: `dropIndex` moved onto the hit paths

`remove( Key )` no longer invalidates the sidecar index before scanning. The drop now sits inside the two `removeBound`
hit blocks, and inside `remove`'s `h.map != null` branch — which keeps an **unconditional** drop, because the sidecar
indexes `hashes`/`data` and a map remove never shifts them.

**Effect, as a state invariant** (the claim to rely on):

| after… | index present |
| --- | :---: |
| `attachSidecar` | yes |
| a **hit** `remove` | **no** — `compact` shifts every slot the sidecar holds |
| a **miss** `remove` | **yes** — nothing shifted |

Before this, every lane read `no`. The miss path matters because `UDFImpl.resolveValues`' rest tail terminates with a
guaranteed miss on every `.…rest` call.

**Timing: small but real.** On a tail read, the miss arm saves **−1.1 / −0.5 / −2.6 / −4.4 ns** at n=5/13/30/50 (jar-to-jar,
so the identical O(n) miss scan cancels). No single cell clears 2σ and it should not be quoted as a win — but all four point
the same way and both controls sat flat, which is a consistent direction rather than noise. It scales with `n` because a kept
index answers in O(1) while a dropped one walks to the tail. **The case for the change is the invariant above, not this
table** — the rest tail's guaranteed miss compounds the saving per call.

The shift lane is unchanged (mean ratio delta −0.029 ± 0.064 over 12 cells), which is correct — nothing here touches the shift.

**Invalidates:** nothing. `DeleteBench` is unaffected by construction; `DeleteReadBench` was added the same day.

### `compact( Holder, int )` — the `n` parameter is gone

The body reads `x.count` itself. Not a redundant-equals case: the unbound lane reads `x.count` **before** the scan (that
read bounds the loop and the `return false`), the synced lane re-reads it after `lock()`. The body's own read is
authoritative, which is why callers never needed to pass it.

### `deleteThenReadBench` added — `DeleteReadBench`

New cells for the cost a delete imposes on the read that follows it. Three designs were needed; the first two could not
answer the question, and both are recorded here because they will look correct to the next person:

- An arm that deleted an **always-present** key measures the **hit** path, and a hit must still drop the index. It cannot
  observe the fix.
- An arm that read **slot 1** cannot distinguish a sidecar probe from a scan, because `scanSmall` terminates after two
  comparisons there. The A/B came back null for that reason, not a genuine one.
- The arm that reads the **tail** slot is the one that can see it — but both arms still pay the identical O(n) miss scan,
  so only a jar-to-jar comparison isolates index survival.

**Measurement traps found on the way, worth knowing before the next grid:**

- A **bound** holder takes `getArm`'s `synced` branch → `getArmBound`'s seqlock loop with EPOCH loads, **not** a bare
  `s.get()`. Any "sidecar probe" cell on a bound holder includes the seqlock.
- `@Setup( Level.Invocation )` lands as a constant **level shift**, not variance — error bars stayed at ±0.13–0.31 ns. Read
  within-pair deltas, but remember the delta still contains the `remove` call unless the pair is matched on everything except
  the index state.
- `DeleteBench` refills at `2 × size` puts per invocation (B/op flat at ~57/slot), so **no absolute ns/op in the delete grids
  is a delete cost**. Ratios and within-pair deltas only.

### `RESULTS.md` gains a DELETE section and a routing guide

The four shape tables all exclude delete, which made the holder look like a win everywhere. `RESULTS.md` §DELETE now carries
the shift grid (ratio 1.21×–1.89×), the sidecar invariant, and the caveats.

*Superseded 2026-12-08 — that 1.21×–1.89× ratio is the **bound** lane. The drain runs unbound: see the `DeleteBench` entry
at the top of this section for the 0.77–1.35× that actually applies.*
The guide at the top of the file routes a question to a table, because the sections are ordered by capture date, not by what
they answer.

---

## 2026-12-07

### `fnValues` threshold sweep and `dedupeLastWins()`

`SizingBench.fnValues{Scan,Blind,Reverse}` over occupancy 1–500. Crossing at **n≈6–7**: scan wins at n≤5, reverse at n≥8,
and the margin only grows (23% at n=50, 73% at n=500). The scan is O(n²) from its per-slot duplicate compare; the reverse arm
is O(n) and its dedupe pass costs a flat 0.42 ns/slot.

**Invalidates:** nothing. New cells; table in `RESULTS.md` §fnValues.

---

## 2026-12-05

### Index correctness under growth, and the discard tears

- **`resize` drops the index** — an unbound grow swaps arrays inside the same holder, so a surviving table would index past
  its own length.
- **A retained index is re-bound across a grow** — the existing gate only covered the holder dropping its own; the pooled
  refill keeps the reference.
- **`discardBulk` modelled**, with four jcstress arms; the two discard arms are **RED on a clean tree**, which is the
  intended state — they describe the primitive, not a reachable CFML interleaving.
- **`publishSlot`'s unfenced count advance** tested against a mid-fill scan.

**Invalidates:** every arm-3 read number captured before this, since the index can now be dropped by a grow.

### Footprint and the `INDEX_THRESHOLD` band

Footprint gate wired onto the band boundaries `capacityFor` actually steps on, so the threshold is read off CI rather than a
hand table. `arm3unbound` sweep gains 8/16/20. The index costs **+104 B at n=13**, and the holder/sidecar capacity tables now
print together because they diverge past n=32.

---

## 2026-12-04

### Arm 4 — the index on the `Holder` behind `-Dkv.flatIndex`, then stripped

Both shapes shared one static probe so a flat-vs-sidecar delta was the pointer chase and nothing else. **Stripped the same
day** once open question 4 closed: the holder carries one index shape, and `verify` runs once because there is nothing left to
gate twice.

**Note for anyone reading old captures:** the `arm3flat` leg and its two cells no longer exist. Any `r<round>-arm3flat`
capture in `test-output/ci/` refers to code that is not in the tree.

### Arm 3 — the open-addressed sidecar

An open-addressed index over the holder's pairs, with the read arm, build cells and five gates that price and police it.
`populateHolderCold` added because the floor's cold build cell allocated a holder no other build cell paid for.
**`INDEX_THRESHOLD` is the decision this arm exists to make.**

### `SHARED_NULL` poisons `equals` and `hashCode`; bound reads acquire the epoch

Bound reads now acquire the epoch, and `SHARED_NULL` poisons `equals`/`hashCode` so a present-null cannot be confused with
absent. Converted reads probe **once** via a sentinel.

---

## 2026-12-03

### Prefill arms and the matrix merge

Stripped fill, validated scan and slot table, cursor window, plus the gate filters that price them. CI gains prefill gate
legs, and `matrix.awk` merges every leg into one table.

### `verify.bat` builds the jcstress module

So a stress-module break cannot hide behind a green `verify`. This is the change that closed the "stale `isBound()` sat red
behind a green `verify.bat`" hole.

### Port the remaining `KVBackend` surface

`asMap`, `firstKey`, `lastKey`, `clear`, key/value iterators, `sync`, plus `bind`/`isSynced` matching the branch's order —
for the diff against `lucee8/core`.

---

## 2026-11-30

### The mask is gone from every read path

Sequence worth reading, because the conclusion reversed twice:

1. **`c4`/`c6`** — bound reads acquire the epoch; `SHARED_NULL` poisons `equals`/`hashCode`.
2. **`putLocked`/`put` take the mask** behind `kv.putMask` — **measured slower on overwrites**, kept off.
3. **Unbound `get()` drops `matchMask`** — the scalar scan wins on hits at every `n` and ties on misses.
4. **`getBound` drops `matchMask` and the tier** for one early-exit acquire scan.
5. **`c2` drops the dead `putMask` branch**; `c5` short-circuits the empty bound scope.

**Lesson recorded in the model:** `matchMask` built the whole n-long mask whether the key was present or not, so a holder read
had **no miss fast-path** — hit and miss cost the same above ~50 keys. That is why `structKeyExists` on a wide scope is not
cheaper than `get`.

### `ARRAYCOPY_TAIL` locked at 12

The shift compaction is gated on tail length: `arraycopy` above the threshold, the scalar loop below. The `kv.copyTail` knob
was dropped when 12 was locked.

**This is the constant the remove lane's cost model turns on.** It appears twice — the unbound `compact` and `removeBound`'s
synced twin — and both gates must stay in step.

### Tier 1 scan for n≤8, `0L` reserved as the cleared-slot sentinel

`0L` is now the unused-slot value, and it is a contract: `KeyImpl.createHash64` remaps a hash of 0 to 1, so a real hash can
never be it. That is what makes `hs[last] = 0L` an unambiguous empty marker, and what makes `validateBulk`'s `hash == 0L`
check sound.

### `WalkVsDelete` — a walk racing compaction

A `for-in` over a holder while another thread `structDelete`s: step-to-step consistency across a walk. **This was the
documented gap** — `IteratorPairVsDelete` proved only that a *single* slot is read inside one epoch window.

### Overwrite path: the CAS costs 21%, plain holds takes 40% off, both 59%

Rounds 21–22. `gate.sh` learns the overwrite gate.

---

## 2026-11-29

### The shape matrix, and the append table invalidated

120 cells, four tables — **and one invalidated in place.** The PUT-append table measured **overwrites** after the first `size`
operations: `absentKey()` cycled a pool against a target that never removes, so every key named was already present. The cell
was removed rather than fixed, because a steady-state append at fixed `n` needs a key that has never been inserted and a
target that never grows past `size` — requirements that contradict each other for more than `size` operations.

**The marking is the lesson: a table that measures something other than its title looks exactly like one that doesn't.**

### The stride-2 layout gate

### `MapArr` is two probes, and the map baselines were 2× inflated

`MapArr.get` is `map.containsKey( key ) ? map.get( key ) : NOT_FOUND` — **two probes**, because `null` means
present-with-null. Every map baseline in `shapes-get.txt` / `shapes-put.txt` was inflated by one probe. The real holder-vs-sync
crossover is **n≈50**, not n≈256.

**`MapArr` was deliberately not fixed** — `ReadBench`, `IteratorBench`, `DeleteBench`, `FootprintBench` and `Verify` all
depend on the null contract. `ShapeBench` carries its own single-probe arms.

---

## 2026-11-28

### Phase 6 gate cells and the CI jcstress workflow

Blind put, template copy, isolation probe. Arm/x86 jcstress on dispatch, with negative controls on both arm races, and the
step summary reading thresholds as ratios.

### `Scope.Thread` discipline

Both were real bugs, not style: on a `Scope.Benchmark` instance every field access goes through JMH's synchronized wrapper
and threads contend on the same holder. `cursor` cost **10 ns per get** (10.6 → 0.6 once moved), and a toggle pair's ~2%
delta was smaller than the contention it was measured through.

---

## 2026-11-27

### `Key` caches its hash like `KeyImpl`

`h64` is computed once at construction, so the scan compares a long instead of walking a String. Benchmarks preallocate keys
outside the measured op, which is what a compiled page does with its static `keys[]`.

### Three bind map shapes across read and scan cells

`LINKED` (synchronized `LinkedHashMap`, what `arguments` does), `REGULAR` (synchronized `HashMap`, what `local` does), `CHM`.

### Growth floor 16 as a sysprop knob; reset clears lock state; unordered convert

Sync to the shipped holder.

---

## 2026-11-26 — the spike starts

`KeyValueHolder` model, `verify` gate, JMH cells and jcstress tests for **bindable scopes without conversion**: a scope
publishing its own `[key, value]` array instead of migrating into a `LinkedHashMap` and wrapping it, so `setBind( true )`
becomes a flag flip.

The model follows the **shipped 9.0 holder and `KeyImpl`**, not the older spike. The post-port fixes — the `fill()` fence and
the middle-shift discipline — are carried from the start, because the 2026-10-30 ARM runs are what caught them.

---

## What a change here invalidates

Use this before quoting a capture.

| you changed | re-measure |
| --- | --- |
| `compact` / the shift / `ARRAYCOPY_TAIL` | `DeleteBench` (the whole grid) |
| the index (`Sidecar`, `attachSidecar`, `dropIndex`) | `ScanBench` arm-3 cells, `DeleteReadBench`, the footprint gate |
| the scan (`scanSmall`, tiering, the mask) | `ReadBench`, `ShapeBench` GET tables, `ScanBench` |
| the read path / epoch / publication | `ReadBench`, `BindBench`, every `*Bound` cell |
| `capacityFor` / the growth floor / presize | `SizingBench`, the footprint gate, `growth.txt` |
| the fill (`putBlind`, cursor, `beginBulk`) | `SizingBench` fill cells, the prefill legs |
| `MapArr`'s shapes | `ShapeBench` map columns only — the holder columns never went through it |

**`MapArr` is shared** by `ReadBench`, `IteratorBench`, `DeleteBench`, `FootprintBench` and `Verify`, all of which depend on
its null contract. Changing it changes five benchmarks' comparators at once.
