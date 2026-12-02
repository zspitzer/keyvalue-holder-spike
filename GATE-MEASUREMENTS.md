# KV phase 6 — gate measurements

The capture log for the holder's internals. One section per round: the host header as the capture recorded it, the flags, the table, and what the round established. Numbers live here, verdicts live in
`lucee-projects/runtime/scope-pool/kv-phase-6-holder-internals.md`.

Captures are produced by `ci/gate.sh` and land in `test-output/analysis/` (gitignored — this file is the record, the capture is the artifact). **A capture is named `<round>-<gate>`, with the host or shard suffix when it matters:** `r1-stride2-laptop.txt`, `r2-stride2.txt`, `r3-miss-s0.txt`. The number orders the rounds, the gate says what it measured, and the host and flags are inside the header. Run a round with:

```sh
TAG=r5-shape ./ci/gate.sh gate shape          # a decision: -f 3 -wi 3 -i 8
TAG=r5-shape-s ./ci/gate.sh smoke shape       # direction: -f 1 -wi 2 -i 3, sharded
./ci/gate.sh baseline stride2                 # freeze the accepted capture -> <gate>-baseline.txt
```

## The arms, and what each one is allowed to decide

| arm | flags | wall on the 9950X3D | decides |
| --- | --- | --: | --- |
| `smoke` | `-f 1 -wi 2 -i 3` | ~18s sharded | direction only |
| `gate` sharded | `-f 3 -wi 3 -i 8`, `SHARDS=4` | ~3 min | **ratios**, iteration |
| `gate` unsharded | `-f 3 -wi 3 -i 8` | ~7 min | absolute numbers, the decision |

Sharding runs N concurrent single-threaded JMH invocations. It cuts wall time about 2.5× at 4 shards rather than 4×, because fork startup and shared memory bandwidth eat the rest, and it **inflates absolute ns by 3–18%** while preserving ratios. Stride-2 against bare at n=5 is 0.48 unsharded and 0.51 sharded; at n=50 it is 1.16 and 1.17. So a sharded row may be compared to another sharded row, never to an unsharded one.

## Round 1 — laptop gate, `stride2`, 2026-11-29 — **SUPERSEDED**

`test-output/analysis/r1-stride2-laptop.txt` (`-f 2 -wi 3 -i 5`, JDK 25.0.5.1, x86 AVX-512, no host header in the capture). 10 samples/cell. Frozen as `r1-stride2-baseline.txt`.

| cell | n=5 | n=13 | n=50 |
| --- | --: | --: | --: |
| `getHitHolderBare` | 8.0 | 7.5 | 15.5 |
| `getHitHolderSameInstance` | 7.4 | 6.9 | 21.0 |
| `getHitStride2Distinct` | 7.3 | 7.7 | 23.8 |
| `getHitStride2Same` | 4.6 | 8.6 | 19.8 |
| `getMissStride2` | 6.6 | 12.4 | 42.6 |

This is what the spec's "the answer is hybrid" was argued from. It is superseded by round 2, and two of its rows were never decidable: `getHitHolderSameInstance` at n=50 carries ±13.4 on a 21 ns score, and `getHitStride2Distinct` at n=5 carries ±3.8 on a 7.3 ns score. The sweep also lacks n=8 and n=30, which are the two sizes the size-tiered design turns on.

## Round 2 — desktop gate, `stride2`, unsharded, 2026-11-29 — **decision**

`test-output/analysis/r2-stride2.txt`, `-f 3 -wi 3 -i 8`, sweep `5,8,13,30,50`, 24 samples/cell, 7m07s.

```
# host=x86_64 nproc=32
# java=openjdk version "25.0.5.1" 2026-11-17 LTS
# cpu= AMD Ryzen 9 9950X3D 16-Core Processor
# vector_flags=ArrayOperationPartialInlineSize=0 MaxVectorSize=64 UseAVX=3 UseSuperWord=true
# jvm_flags=<none>
```

| cell | n=5 | n=8 | n=13 | n=30 | n=50 |
| --- | --: | --: | --: | --: | --: |
| `getHitHolderBare` | 5.2 | 4.4 | 4.6 | 6.8 | 8.3 |
| `getHitHolderSameInstance` | 4.8 | 3.8 | 4.2 | 6.2 | 8.5 |
| `getHitStride2Distinct` | 2.5 | 3.1 | 3.9 | 6.7 | 9.6 |
| `getHitStride2Same` | 2.5 | 3.1 | 3.9 | 6.6 | 9.7 |
| `getMissStride2` | 3.7 | 4.6 | 6.0 | 10.5 | 17.6 |

Error bars are ±0.1 to ±0.5 on all 24 cells, so nothing in this table is noise-limited.

**What it established.**

- The host is far faster than the laptop on the same cell: `getHitHolderBare` at n=50 is 8.3 against the laptop's 15.5. Absolute ns are host-bound, so no laptop figure in the spec may be quoted again without re-measuring.
- Error bars collapsed against the laptop's ±1.2 to ±13.4. The laptop's "stride-2 loses at n=50 on both hit paths" was partly noise.
- **Stride-2 wins hits at n=5, 8, 13 and 30** (0.48×, 0.72×, 0.86×, 0.97× against bare) and loses at n=50 (1.16×).
- **Identity-first buys nothing on this host.** `getHitStride2Same` and `getHitStride2Distinct` track each other within 0.1 ns at every size, and `getHitHolderSameInstance` beats `getHitHolderBare` by less than 0.6 ns. The prize in stride-2 is dropping the `long[]`, not the identity branch — so the identity-first ordering item dies without needing the compiled-page same-instance count.

## Round 3 — desktop gate, `miss`, sharded 4, 2026-11-29 — decision-grade direction, ratios only

`test-output/analysis/r3-miss.txt` (shards `r3-miss-s0..2`), `-f 3 -wi 3 -i 8`, `SHARDS=4`, 24 samples/cell. Sharded, so read the ratios rather than the ns.

| cell | n=5 | n=8 | n=13 | n=30 | n=50 |
| --- | --: | --: | --: | --: | --: |
| `getMissHolderBare` | 3.5 | 3.8 | 3.9 | 5.5 | 7.8 |
| `getMissHolderBound` | 4.1 | 4.3 | 4.4 | 6.3 | 8.3 |
| `getMissStride2` | 4.3 | 5.1 | 6.4 | 11.1 | 18.6 |

**What it established.** The parallel `long[]` wins the miss at every size and the gap widens: 1.22× at n=5, 1.64× at n=13, 2.04× at n=30, **2.39× at n=50**. A miss is what `structKeyExists`, `IsDefined` and the unscoped-name cascade do, so it is not a rare path. The laptop's 42.64 against ~15 was the same direction with worse numbers.

## Round 4 — desktop gate, `stride2`, sharded 4, 2026-11-29 — the sharding calibration

`test-output/analysis/r4-stride2-s4.txt` (shards `r4-stride2-s4-s0..2`), same flags as round 2 with `SHARDS=4`, 2m53s against round 2's 7m07s.

| cell | n=5 | n=13 | n=50 | sharded / unsharded |
| --- | --: | --: | --: | --: |
| `getHitHolderBare` | 5.8 | 4.7 | 8.7 | +12% / +3% / +6% |
| `getHitStride2Distinct` | 3.0 | 4.2 | 10.3 | +19% / +6% / +7% |
| `getMissStride2` | 4.2 | 6.4 | 18.6 | +15% / +6% / +6% |

Ratios survive the sharding; absolute ns do not. This is why the tiers above split at ratios rather than at fork count.

## Round 5 — desktop gate, `shape`, unsharded, 2026-11-29 — the map baseline on this host

`test-output/analysis/r5-shape.txt` / `.json`, `-f 3 -wi 3 -i 8`, sweep `5,8,13,30,50`, the six `getHit` columns, 24 iterations per cell, 8m33s.

| cell | n=5 | n=8 | n=13 | n=30 | n=50 |
| --- | --: | --: | --: | --: | --: |
| `getHitHolderBare` | 5.18 | 4.60 | 4.95 | 7.07 | 9.47 |
| `getHitHolderBound` | 6.18 | 5.15 | 5.44 | 8.01 | 9.70 |
| `getHitHm` | 2.54 | 2.80 | 3.92 | 3.37 | 3.18 |
| `getHitHmSync` | 9.30 | 9.08 | 9.12 | 8.94 | 8.87 |
| `getHitLhm` | 2.73 | 2.87 | 2.99 | 2.96 | 2.84 |
| `getHitLhmSync` | 9.40 | 9.24 | 9.92 | 9.32 | 9.54 |

**The unbound read against a bare `HashMap` is 2.0× / 1.3× / 3.0×** at n=5 / 13 / 50 — the n=13 gap is far smaller than the laptop's 1.5×, because the bare map's own probe got slower here.

**The crossover against the `synchronized` maps moved.** Against a sync `HashMap` the holder wins at n=30 (7.07 vs 8.94) and loses at n=50 (9.47 vs 8.87), so the crossover is **n≈40**, not the laptop's n≈50. Against a sync `LinkedHashMap` it still wins at n=50 (9.47 vs 9.54) — that crossover is past n=50. A monitor costs ~9 ns on this host, not the ~16 ns the laptop capture implied.

The bare-map columns are single-probe `map.get(key)`, so unlike `RESULTS.md`'s `shapes-get.txt` baselines they carry no `containsKey()` + `get()` inflation.

## Round 6 — CI gate, `stride2`, sharded 4, JDK 27, 2026-11-29 — arm and x86 together

Run `46323080451`, sha `5a08351`, `mode=quick repeat=1`, 11m10s, both arches. Captures `stride2-gate.txt` per job with shards `stride2-gate-shard0..2.json` — the `tag` input did **not** reach `ci/gate.sh` because the step assigned `TAG` as a shell variable instead of exporting it into the invocation, so the tag was ignored and the two jobs wrote the same capture name. Fixed forward in the workflow.

| cell | arm n=5 | arm n=13 | arm n=30 | arm n=50 | x86 n=5 | x86 n=13 | x86 n=30 | x86 n=50 |
| --- | --: | --: | --: | --: | --: | --: | --: | --: |
| `getHitHolderBare` | 8.8 | 9.3 | 15.4 | 19.5 | 12.4 | 14.6 | 23.2 | 26.8 |
| `getHitStride2Distinct` | 5.2 | 9.1 | 16.5 | 24.5 | 9.5 | 14.1 | 25.4 | 38.8 |
| `getHitStride2Same` | 5.2 | 9.1 | 16.4 | 24.6 | 5.5 | 9.3 | 16.6 | 26.3 |
| `getHitHolderSameInstance` | 8.0 | 8.9 | 14.9 | 18.9 | 9.9 | 9.3 | 13.9 | 18.7 |
| `getMissStride2` | 8.4 | 16.7 | 30.3 | 46.7 | 12.3 | 20.4 | 37.6 | 63.9 |

**stride-2 / parallel-array ratio** — desktop round 2 was 0.48 / 0.86 / 0.97 / 1.16 at n=5 / 13 / 30 / 50. Arm: **0.59 / 0.98 / 1.07 / 1.26**. x86: **0.77 / 0.97 / 1.10 / 1.45**. Same direction, and both runners disagree with the desktop at **n=30**: the desktop read that as a 0.97× win, both CI arches read it as a loss. That moves the crossover from n≈30 to **n≈13**, which only strengthens the round 2 verdict — the win shrinks to n≤8.

`getHitStride2Same` tracks `getHitStride2Distinct` on arm within 0.1 ns at every size, which confirms identity-first buys nothing. On x86 they diverge (5.5 against 9.5 at n=5, 26.3 against 38.8 at n=50), but the x86 bars are ±2.7–±6.8 ns on a 4-core shared runner, so that is noise, not an effect.

Host headers: arm `MaxVectorSize=16, ArrayOperationPartialInlineSize=16`; x86 `MaxVectorSize=32, UseAVX=2, ArrayOperationPartialInlineSize=0` — neither runner vectorises like the 9950X3D (`MaxVectorSize=64, UseAVX=3`). Both legs ran jcstress clean with the negative control firing on arm.

## Round 7 — CI gate, `stride2`, sharded 4, JDK 27, `stress=off`, 2026-11-29 — repeatability, arm vs x86

Run `46324499114`, sha `ac269b7`, both arches, the first ratios-only dispatch. The jobs went red on the `step summary` step only: with `stress=off` there is no `jcstress.txt` or `novalidate.txt`, and `pipefail` turned a `grep` on an absent transcript into an aborted step (exit 2). Fixed in `3f7d808` by reading an absent transcript as empty. The gate leg passed and the capture arrived named `r7-stride2.txt` with `r7-stride2-shard0..2` — the `TAG` export fix works, so CI captures now carry a round name like a desktop one.

| n | round 6 arm | round 7 arm | round 6 x86 | round 7 x86 |
| --: | --: | --: | --: | --: |
| 5 | 0.59× | 0.60× | 0.77× | 0.47× |
| 8 | 0.77× | 0.77× | 0.84× | 0.94× |
| 13 | 0.98× | 0.98× | 0.97× | 1.25× |
| 30 | 1.07× | 1.07× | 1.10× | 0.97× |
| 50 | 1.26× | 1.27× | 1.45× | 1.25× |

**Arm repeats to ±0.01×; x86 swings ~0.3× between rounds.** Same flags, same runner type, nothing changed in the jar. Both arches still matter equally — x86 is not decorative output, it just needs more rounds or a bigger `repeat` before its ratio resolves a threshold. Round 8 dispatched arm alone by mistake; round 9 goes back to `arch=both` with `repeat=2`.

## Round 9 — CI gate, `stride2`, sharded 4, JDK 27, `stress=off repeat=2`, 2026-11-29 — the capture and the summary both land locally

Run `46325668563`, sha `eb88aca`, `arch=both`, success. This is the first round that downloaded cleanly end to end: `r9-stride2.txt`, `r9-stride2-shard0..2.txt/json` and `summary.md` in each artifact. Absolute ns still mean nothing on a shared runner; the ratios do.

| n | arm | x86 | desktop (round 2) |
| --: | --: | --: | --: |
| 5 | 0.59× | 0.55× | 0.48× |
| 8 | 0.77× | 0.64× | 0.72× |
| 13 | 0.98× | 0.79× | 0.86× |
| 30 | 1.07× | 0.92× | 0.97× |
| 50 | 1.27× | 1.36× | 1.16× |

Arm repeats round 7 exactly. x86 now reads **n=30 as a win** (0.92×) where arm reads a loss (1.07×) — so n=30 is genuinely marginal rather than one arch being wrong, and the crossover sits between 13 and 30 depending on the host. Everything above n=30 is a loss on all three hosts, which is the verdict item 5 rests on.

One cosmetic gap in `summary.md`: the `grid fork flags` row prints the literal `$([ "on" = "off" ] && ...)` instead of the resolved flags, because the quotes around the substitution stop bash expanding it.
## Rounds 10–13 — desktop gate, `mask`, 2026-11-29 — item 2's peel, and it is a tier

Code measured: the peel shape, committed as `f0313a9`.

`r10-mask-peel.txt` (peel everywhere), `r11-mask-nopeel.txt` (the existing variable-trip `matchMask`), `r12-mask-tiered.txt` and `r13-mask-tiered.txt` (peel only when `n <= 8`). Cell: `getHitHolderBare`, `-f 3 -wi 3 -i 8`, unsharded, `ArrayOperationPartialInlineSize=0 MaxVectorSize=64 UseAVX=3`.

| n | no peel | peel everywhere | tiered (r13) |
| --: | --: | --: | --: |
| 5 | 5.04 | 5.07 | 5.30 |
| 8 | 4.14 | **2.95** | **3.78** |
| 13 | 4.51 | 4.64 | 4.53 |
| 30 | 6.58 | 7.57 | 6.76 |
| 50 | 8.46 | 9.75 | 9.39 |

The constant-8 block pays exactly at `n == 8` (−29% against the variable trip count) and costs everywhere above it, because `mask |= ... (1L << (i+j))` inside a nested loop is not a shape SuperWord vectorises — past 8 you get loop overhead, not SIMD. So item 2 is a tier, not a win: peel for `n <= 8`, the existing loop above it. `verify.bat` passes with the peel wired in.

`r12-mask-tiered` came back with bars ±0.54 at n=13 and ±2.33 at n=50 against ±0.015 and ±0.223 in `r13` — same code, same flags, so that round is machine noise and is not used. Repeat-before-believing applies on the desktop too, not just on the shared runners.

### Rounds 14–16 — the same cell with the vector flags changed

Code measured: `f0313a9`, unchanged — only the JVM flags differ.

| n | r13 tiered | r14 `-XX:ArrayOperationPartialInlineSize=64` | r15 `-XX:-UseSuperWord` |
| --: | --: | --: | --: |
| 5 | 5.30 | 5.53 | 5.38 |
| 8 | 3.78 | 3.85 | 4.09 |
| 13 | 4.53 | 4.92 | 4.78 |
| 30 | 6.76 | 7.53 | 8.13 |
| 50 | 9.39 | 9.53 | **11.62** |

`ArrayOperationPartialInlineSize=64` is not a win — the JDK's `ArraysSupport.mismatch` intrinsic does not beat the hand-written loop here, and both probe runs came back with bars wider than r13's (±1.23 and ±1.11 at n=30 against ±0.135), so treat these as directional. Turning `UseSuperWord` off costs +24% at n=50, which is the evidence that the vectorised mask is doing real work at large `n` and that item 2's "still unvectorised above 8" is worth attacking.

**Round 16 is a diagnosis, not a measurement.** A chained background run (`gate mask` twice, sequential) exited 127 with `./ci/gate.sh: line 133: i: command not found` after the second leg, because `ci/gate.sh` was edited while it was executing — bash re-reads the script at its current offset, so shifting lines makes it run a fragment. Both captures in that task (`r14-mask-inline`, `r15-mask-nosuperword`) contain full results and their headers confirm the flags landed, so the numbers above stand. Never edit a script a background task is running.

### Round 17 — CI `gate=mask`, run `46327303892` (sha `705cf67`), `arch=both stress=off grid=off`

The first CI mask round that produced benchmarks. The earlier dispatch (`46327024919`) failed on both jobs with `No matching benchmarks` and an empty capture: `mask) CELLS='ShapeBench\.getHitHolderBare$'` had no wrapping group, and the shard split strips the class prefix and the group, so the regex became `ShapeBench\.(ShapeBench\.getHitHolderBare$)$`. Locally the gate runs `SHARDS=1`, so rounds 10–16 never hit it. Fixed at `705cf67`.

`grid=off`, so there are no ratios — absolute ns on shared runners, comparable only across the two arches, and inflated by `SHARDS=4` against the desktop:

| n | arm | x86 |
| --: | --: | --: |
| 5 | 8.93 | 7.93 |
| 8 | 6.36 | 5.23 |
| 13 | 9.37 | 7.66 |
| 30 | 15.43 | 10.81 |
| 50 | 19.39 | 15.37 |

Arm is slower than x86 at every size on this cell, which matches arm's `MaxVectorSize=16` against x86's 64 — the mask loop has nothing wide to do on arm. Both bars are tight (±0.02–0.11), so the ordering is sound even though the absolutes are not quotable.

### Round 18 — desktop gate, `mask`, tier 2 (fixed-64) against the `n`-bounded loop

Code measured: the working copy on `eb6ee65`. Tier 2 was never committed — option 2 deleted it, so this shape exists in no sha and cannot be re-run. The numbers stand as the reason it was dropped.

| n | `r18-mask-fixed64` tiered | `r18b-mask-notier` (`-Dkv.noTier=true`) | tier in play |
| --: | --: | --: | --- |
| 5 | **2.90** | 5.05 | tier 1 `scanSmall` |
| 8 | 4.26 | 4.60 | tier 1 `scanSmall` |
| 13 | 5.03 | 4.72 | `n`-bounded loop |
| 30 | 6.75 | 6.25 | `n`-bounded loop |
| 50 | **10.71** | 8.66 | tier 2 fixed-64 |

`ShapeBench` presizes at `size + 16`, so only `n=50` (capacity 66) ever reached tier 2; 13 and 30 stayed on the `n`-bounded loop by construction. Tier 1 is the win — mask-free, no `numberOfTrailingZeros`, −42% at `n=5`. Tier 2 is a loss at +24%: it reads 64 slots where 50 are live, and round 15 had already shown C2 vectorises the `n`-bounded loop without a constant trip count. A `n >= 64` branch was rejected on population as well as measurement — a lazily grown scope reaches capacity 64 only past `n=32`, and real scopes cluster at 13–15.
### Round 19 — desktop gate, `mask`, option 2 (tier 1 + `n`-bounded loop only), sha `9c119bd`

First mask round measured against a committed sha, so it can be re-run.

| n | `r19-mask-tier1` | `r19b-mask-notier` (`-Dkv.noTier=true`) | shape |
| --: | --: | --: | --- |
| 5 | **2.77** | 5.12 | tier 1 `scanSmall` |
| 8 | **3.14** | 4.41 | tier 1 `scanSmall` |
| 13 | 4.57 | 5.01 | `n`-bounded loop |
| 30 | 7.20 | 6.55 | `n`-bounded loop |
| 50 | 9.56 | 9.38 | `n`-bounded loop |

Tier 1 holds: −46% at `n=5` and −29% at `n=8` against the mask loop, with bars at ±0.121 and ±0.011 — the tightest this cell has ever produced on this host, and `n=8` at 3.14 ns beats both round 13's peel (3.78) and round 18's tier-1 pass (4.26). Above 8 the two shapes agree within their bars; `n=30` is the only row where they disagree, and its bar (±0.539) is wide enough to cover the gap.

### Round 20 — CI `gate=mask`, run `46329036608` (sha `9c119bd`), `arch=both stress=off grid=off` — tier 1 corroborated on both runners

| n | arm | x86 | round 17 arm | round 17 x86 |
| --: | --: | --: | --: | --: |
| 5 | **5.90** | **4.48** | 8.93 | 7.93 |
| 8 | **6.14** | **4.98** | 6.36 | 5.23 |
| 13 | 9.37 | 7.65 | 9.37 | 7.66 |
| 30 | 15.42 | 10.81 | 15.43 | 10.81 |
| 50 | 19.36 | 15.38 | 19.39 | 15.37 |

Same runner, same `SHARDS=4`, only the holder code changed. Tier 1 moves `n=5` by −34% on arm and −43% on x86, and everything above 8 is unchanged to within ±0.05 ns — which is the confirmation the desktop round could not give on its own. `grid=off` again, so these stay absolute ns on shared runners: the arm-vs-x86 ordering is usable, the absolutes are not.
## Round 21 — desktop gate, `overwrite`, unsharded, 2026-11-30 — the epoch CAS on the overwrite path, and it moved nothing

Working copy on `9c119bd`. `putLocked`'s overwrite branch swapped `storeStoreFence()` + `ELEMENT.setRelease` for `EPOCH.compareAndSet( x, e, e + 1 )` → `ELEMENT.setOpaque` → `EPOCH.setRelease( x, e + 2 )`, `AssertionError` on a CAS failure. Against the pre-CAS band of 22–25 ns it did not move:

| n | with CAS |
| --: | --: |
| 5 | 21.06 |
| 8 | 22.40 |
| 13 | 21.23 |
| 30 | 21.75 |
| 50 | 23.99 |

On x86 the swap trades one lock-prefixed instruction for another (`lock cmpxchg` for `lock addl $0, (%rsp)`), so the cost never leaves the write. Round 22 is what shows where the cost actually sits.

## Round 22 — desktop gate, `overwrite`, unsharded, 2026-11-30, sha `4f42c86` — the write cliff is fences, not the CAS

Four combinations in one build, run sequentially in one background task: `verify.bat` passed (23 assertions) before the first cell. `forks=3`, `sweep=5,8,13,30,50`, `shards=1`, `MaxVectorSize=64 UseAVX=3 UseSuperWord=true`. `putOverwriteHolderBound` ns/op, with the bare-map column from the default run:

| n | default (CAS + volatile holds) | `-Dkv.noCas=true` | `-Dkv.plainHolds=true` | both | bare map |
| --: | --: | --: | --: | --: | --: |
| 5 | 17.34 | 13.75 | 10.34 | **7.07** | 3.37 |
| 8 | 17.49 | 13.38 | 10.17 | **7.43** | 3.52 |
| 13 | 17.44 | 13.46 | 10.25 | **7.83** | 3.84 |
| 30 | 18.32 | 13.89 | 10.76 | **8.48** | 4.77 |
| 50 | 18.77 | 15.18 | 11.48 | **9.69** | 6.34 |

Bars are ±0.04 to ±0.82, allocation `≈ 10⁻⁴ B/op` and `gc.count ≈ 0` in every cell, so nothing here is GC noise. Against the default column: `noCas` −21%, `plainHolds` −40%, both −59%. `putOverwriteHolderBare` is flat across all four (3.20–6.34 ns), which is the control — the knobs only touch the published path.

Two things that follow, and one that has to be explained:

- **The CAS is a cost, not a wash.** Round 21 read it as flat against a band, but inside one build it is 21% *worse* than the shipped `setOpaque` + `storeStoreFence` shape. Item 4's option (1) loses on this host.
- **The fence, not the CAS, is the cliff.** `holds`/`viaLock` are written on every published write and every delete; making them plain takes 40% off, and with `noCas` the published overwrite lands at 7.07–9.69 ns against a bare map at 3.37–6.34 ns — the gap that made item 4 worth attacking shrinks from ~13 ns to ~3 ns.
- **Default at 17.3–18.8 ns is below round 21's 21.06–23.99 ns on the same shape.** Same host, same flags, same barrier semantics. The likely cause is that `holds`/`viaLock` stopped being `volatile` *fields* in `4f42c86` and became plain fields reached through `HOLDS`/`VIA_LOCK`, so the default path still emits a full barrier but C2 can now keep the field in a register across the call. Not proven — it is a compile-level claim, and it means the −40% is fence removal plus a layout change, not fence removal alone.

`plainHolds` is an ordering claim (only the thread that won `OWNER.compareAndSet` touches those fields; `owner` and `lock` stay volatile), so it is x86-validated only for speed. It ships nothing until jcstress passes on arm64.

## Round 26 — CI gate, `shape`, sharded 4, JDK 27, `arch=both stress=off repeat=1`, 2026-11-30, sha `4e3edf8` — the first shape capture that actually ran

Run `46445105575`, tag `r26-shape`. Both jobs green. This is the first `gate=shape` dispatch on CI to produce any numbers at all: round 25 (`46437950816`) exited 1 on the gate leg and left an empty capture, because the sharding branch rebuilt the pattern as `ShapeBench\.(HolderBound|HolderBare)$` and asked JMH for methods that do not exist — the `shape` cell set carries its shared prefix *outside* the group (`getHit(HolderBound|…)$`), unlike every other gate. `4e3edf8` rebuilds shards from `${CELLS%%\(*}` and fails loudly on a zero-row capture.

`forks=3`, `sweep=5,8,13,30,50`, `shards=4`, JDK 27 Temurin, `knobs=<none>`.

### arm64 (`ubuntu-24.04-arm`, MaxVectorSize=16)

| n | `getHitHolderBare` | `getHitHolderBound` | `getHitHm` | `getHitHmSync` | `getHitLhm` | `getHitLhmSync` |
| --: | --: | --: | --: | --: | --: | --: |
| 5 | 5.84 ± 0.02 | 9.77 ± 0.12 | 5.20 ± 0.01 | 16.02 ± 0.12 | 5.35 ± 0.02 | 16.20 ± 0.12 |
| 8 | 6.12 ± 0.03 | 9.65 ± 0.03 | 4.76 ± 0.02 | 15.96 ± 0.13 | 4.90 ± 0.01 | 15.92 ± 0.11 |
| 13 | 6.99 ± 0.03 | 12.47 ± 0.04 | 6.10 ± 0.02 | 16.55 ± 0.17 | 6.17 ± 0.01 | 16.95 ± 0.16 |
| 30 | 9.34 ± 0.05 | 19.02 ± 0.08 | 5.96 ± 0.08 | 16.85 ± 0.11 | 6.08 ± 0.07 | 16.79 ± 0.15 |
| 50 | 12.28 ± 0.05 | 23.03 ± 0.05 | 5.60 ± 0.05 | 16.53 ± 0.13 | 5.76 ± 0.06 | 16.53 ± 0.26 |

Bars ±0.02–0.26 ns. Allocation `≈ 10⁻⁴ B/op` throughout, so none of this is GC.

### x86 (`ubuntu-24.04`, shared runner)

Same cells, same shape: bare 7.65 → 11.77, bound 11.84 → 22.20, Hm/Lhm 5.9–8.7, Sync variants 18.9–20.7 ns. Bars ±0.5–5.8 ns — wide enough that only the *ratio* is usable here, and the arm leg carries the absolute numbers.

### What it establishes

- **Unbound beats the synchronised maps across the whole sweep.** arm64 n=5: 5.84 vs 16.20 (`LhmSync`) — 2.8×. n=13: 6.99 vs 16.95 — 2.4×. n=50: 12.28 vs 16.53 — still 26% ahead. The gap closes against a *bare* `HashMap` (5.20 at n=5, 6.10 at n=13) but never overtakes it; the holder is not beating a hash map, it is beating the *thread-safe* shape a scope actually has to use.
- **The bound read crosses `LhmSync` around n≈22.** Bound beats the maps up to n=13 (12.47 vs 16.95), loses at n=30 (19.02 vs 16.79) and n=50 (23.03 vs 16.53). The bound path's shape is the reason: above n=8 it runs `matchMask`, which sweeps all n slots rather than breaking at ~n/2, and pays `ELEMENT.getAcquire` per candidate plus the `acquireFence()` and epoch re-validation on top.
- **The maps are flat with n** (5–7 ns bare, 16–20 ns synced, all sizes). That is what makes the holder's growth with n a scan-cost statement rather than a generic "bigger array is slower" observation.

### Caveats

`shards=4` is iteration evidence, not a decision capture — the tight arm bars come from three concurrent single-threaded forks, not from a quieter host. The x86 absolute numbers stay unusable on a shared runner; quote the arm leg.


## Round 35 — desktop + CI + macOS gate, `keys`, sha `a9780e2`, 2026-11-30 — `keys( Key[] dst )`: buffer reuse removes the allocation

`c7` added `keys( Key[] dst )` (fill a caller-supplied array instead of building one) and `gate.sh` grew a `keys` cell priced with `-prof gc`: `keysBound` (the allocating baseline) against `keysDstBound` (reuse) and `keysDstTooSmall` (the fallback branch). `sweep=13,30,50`, `cells=ScanBench\.(keysBound|keysDstBound|keysDstTooSmall|keysEmptyBound|keysEmptyBare)$`, `forks=3 -wi 3 -i 8 -r 500ms`. All ns/op unless stated.

### Desktop (`9950X3D`, MaxVectorSize=64, UseAVX=3, unsharded)

**JDK 25** (`r35-keys-gate-j25.txt`)

| cell | 13 | 30 | 50 | alloc B/call |
| --- | --: | --: | --: | --- |
| `keysBound` | 15.56 | 29.26 | 47.44 | 72 / 136 / 216 |
| `keysDstBound` | **13.06** | **23.75** | **41.58** | ≈0 |
| `keysDstTooSmall` | 18.10 | 35.78 | 47.93 | 72 / 136 / 216 |
| `keysEmptyBare` | 0.44 | 0.55 | 0.57 | ≈0 |
| `keysEmptyBound` | 0.68 | 0.68 | 0.82 | ≈0 |

**JDK 27** (`r35-keys-gate-j27.txt`, `ArrayOperationPartialInlineSize=32`)

| cell | 13 | 30 | 50 | alloc B/call |
| --- | --: | --: | --: | --- |
| `keysBound` | 18.41 | 31.37 | 51.88 | 64 / 136 / 216 |
| `keysDstBound` | **15.22** | **27.36** | **37.11** | ≈0 |
| `keysDstTooSmall` | 16.38 | 37.13 | 62.55 | 64 / 136 / 216 |
| `keysEmptyBare` | 0.44 | 0.44 | 0.54 | ≈0 |
| `keysEmptyBound` | 0.81 | 0.68 | 0.68 | ≈0 |

Reuse is worth −16% / −19% / −12% at 13 / 30 / 50 on JDK 25 and −17% / −13% / −28% on JDK 27, and it takes the allocation to zero — the discarded `Key[]` was an EA phantom, so the win is the array itself, not a copy path. The too-small fallback costs the *old* number, not a slower one: on JDK 25 it lands within a bar of `keysBound` at every size.

### CI (`gate=keys`, `grid=off`, `stress=off`, `shards=4`)

Runs `46499650575` (JDK 25) and `46499668507` (JDK 27), both arches, both green. arm64 carries the absolutes; x86 bars are ±5–32 ns, so its absolute column is not quotable.

| leg | bound 13 / 30 / 50 | dst 13 / 30 / 50 | tooSmall 13 / 30 / 50 | reuse |
| --- | --- | --- | --- | --: |
| **arm64** J25 | 32.76 / 68.82 / 111.47 | **23.77 / 46.13 / 77.06** | 32.84 / 69.21 / 112.38 | −27% |
| **arm64** J27 | 30.26 / 63.31 / 107.07 | **25.31 / 49.54 / 82.14** | 30.11 / 63.20 / 106.99 | −16% |
| x86 J25 | 54.87 / 82.74 / 151.22 | 23.02 / 44.94 / 71.88 | 49.33 / 103.74 / 142.46 | −58% |
| x86 J27 | 61.31 / 95.75 / 169.32 | 24.13 / 48.10 / 76.91 | 50.59 / 111.82 / 132.21 | −60% |

`keysDstBound` is flat across arches and JDKs (23–25 / 45–49 / 72–77) while `keysBound` swings 2× between the legs — reuse also removes the *variance*, because the allocation is what a shared runner is fighting over. That is the reason the x86 ratio column reads far better than its absolute column.

### macOS (`Apple M1 (Virtual)`, nproc=3, MaxVectorSize=16) — a third microarchitecture

New perf-only job (`46919e0`): unsharded, `sysctl` host headers, no jcstress leg. Runs `46526180050` (J25) and `46523003823` (J27). `46522997463` failed the same dispatch on a workflow-side leg, not a measurement.

| cell | J25 13 / 30 / 50 | J27 13 / 30 / 50 |
| --- | --- | --- |
| `keysBound` | 41.22 / 68.41 / 102.72 | 62.93 / 92.12 / 229.68 |
| `keysDstBound` | **31.37 / 54.75 / 89.25** | **56.27 / 83.62 / 132.26** |
| `keysDstTooSmall` | 34.52 / 60.98 / 97.53 | 128.47 / 90.19 / 208.85 |
| `keysEmptyBare` | 3.21 / 3.10 / 3.51 | 7.46 / 5.86 / 4.60 |
| `keysEmptyBound` | 4.63 / 4.23 / 4.23 | 11.82 / 7.53 / 7.30 |

Same shape as everywhere else — reuse wins at all three sizes on both JDKs (−24% / −20% / −13% J25, −11% / −9% / −42% J27). J25 bars are ±4–13 ns; J27 bars are ±9–65 ns, so read that leg as a direction rather than a number.

### `CascadeBench` finally ran (`r35-cascade-b-j25` / `-j27`, desktop serially, declared 0 / 5 / 13)

`gate.sh` passes `-p size=$SWEEP` and `CascadeBench` takes `declared`, so this one stays a desktop capture — no CI leg exists.

| cell | J25 0 / 5 / 13 | J27 0 / 5 / 13 |
| --- | --- | --- |
| `callNoRead` | 12.35 / 38.45 / 80.75 | 11.32 / 41.05 / 89.97 |
| `callNoReadLazy` | **0.40 / 0.32 / 0.38** | **0.48 / 0.48 / 0.48** |
| `missToVariables` | 4.16 / 6.44 / 9.78 | 3.95 / 6.60 / 8.55 |
| `missToVariablesLazy` | 6.87 / 11.19 / 12.93 | 4.09 / 12.30 / 16.07 |

The eager build is entirely the allocation: **232 / 360 / 616 B/call** at declared 0 / 5 / 13, identical on both JDKs, and every probe cell is allocation-free. Lazy removes it completely at ~0.4 ns. It then costs ~2× on a probed-and-missing cascade (J27: 12.30 / 16.07 against 6.60 / 8.55), but four laptop runs of the same two cells land 1.0–1.2× — the laptop's *non-lazy* baseline is 18% wide across runs while the lazy cell is steady at 0.73 ns. So **lazy wins when the cascade is unread, loses when it is probed and misses**, and the size of the penalty stays unresolved.

**Open action:** re-run `CascadeBench.(missToVariables|missToVariablesLazy)` on the desktop at `-f 5` — only that box can re-measure the baseline the 2× rests on. The term that decides the design either way, the production ratio of unread to probed-and-missing cascades, is not answerable from the spike.

### Workflow nits from this round

- The job runs `ci/gate.sh … 2>&1 | tee gate.txt`, but `gate.sh` appends JMH output to `$CAPTURE` rather than stdout, so `gate.txt` in the artifact is only the banner. The numbers are in `r35-keys.txt`, which `*.txt` in the upload list catches. Nothing lost, but the filename lies.
- Both macOS captures printed `round=<unset>` — dispatched before `6f55e28` derived `ROUND` from the tag prefix. The file name carries the round; a dispatch from here gets a real number.
## How a CI round lands here

A CI capture is not read from the run page — it is downloaded into a disposable folder, then copied into this log:

```sh
gh run download <runId> -D /tmp/kv-ci-<tag>                    # summary.md, <tag>.txt, *-shard*.json
gh run view <runId> --log --log-output=/tmp/kv-ci-<tag>/logs   # raw job stdout
```

Both jobs upload `summary.md` (a copy of `$GITHUB_STEP_SUMMARY`, the interpreted table), the `<tag>.txt` capture, the shard jsons and the raw step transcripts. `$GITHUB_STEP_SUMMARY` itself is consumed when the job ends, so the copy in the artifact is the only local way to read the thresholds section. `/tmp/kv-ci-<tag>` is scratch — delete it once the round is written up here. Absolute ns from a shared runner stays unusable; the ratios in `summary.md` are what get recorded.

**Dispatching:** push the spike repo first, since a dispatch runs whatever is on `main`. `stress=off` skips the correctness leg for a ratios-only round; `lucee-projects` commits stay local unless the spec is going somewhere public.
## The verdict this log supports

Deleting `long[] hashes` is **net-negative from n≈13 up**. Stride-2's hit win has already collapsed to 0.17 ns by n=30, while its miss costs 1.64× at n=13 and 2.04× at n=30. Only the n≤8 region pays, and there it pays because of the single-array layout, not because of identity-first. So item 5 closes as: keep the parallel `long[]`, and if anything is taken from stride-2 it is the small-n peel, not the layout swap.
