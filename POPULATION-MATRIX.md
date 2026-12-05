# The population matrix — build a target, then fill it

**Spec for `bench.PopulateBench`.** Design reasoning lives here; numbers in [RESULTS.md](RESULTS.md), provenance in [GATE-MEASUREMENTS.md](GATE-MEASUREMENTS.md).

## What it answers

[The shape matrix](SHAPE-MATRIX.md) prices reads against a target that already exists. This prices the step before it: **a target built from nothing, and the same target refilled from the pool.** That is the other half of the scope question — a scope is created per call, so its construction cost is part of the cost of calling, and `ShapeBench`'s `@Setup( Level.Trial )` states can never show it.

Only `SizingBench` has ever measured a fill, and it does so for the holder alone, at the wrong granularity: the fill loops sit inside the op, so those cells are end-to-end and cannot be read as a per-entry cost against the map shapes. There is no published cell anywhere in this testbed that builds a `HashMap` or a `LinkedHashMap` and charges for it.

## The op

**One build per invocation.** Allocate the target, insert `size` entries, return it. The reported ns is the whole construction, not a slice — divide by `n` if you want per-entry, but the honest reading is total, because that is what a scope pays.

| column | built as |
| --- | --- |
| `bare` | `new KeyValueArrHashed( size + 16 )`, filled, never bound |
| `bound` | same, then `bind()` — the delta against `bare` is publication on a populated holder |
| `Hm` / `Lhm` | `new HashMap( capacityFor( n ) )` / `LinkedHashMap( … )`, filled |
| `HmSync` / `LhmSync` | same, then `Collections.synchronizedMap( … )` — `MapArr.bind` wraps at publication, so the wrapper is part of population, not an extra |
| `CHM` | `new ConcurrentHashMap( capacityFor( n ) )` — the only column with no wrapper |

Same seven columns, same presize rules and the same sweep as the shape matrix, so a population number and a read number for the same `n` can be added to get a scope's whole life.

## Two deliberate exclusions

- **Keys come from a `Level.Trial` pool.** Allocating a fresh `Key` per insert inside the op would fold argument-name construction into a storage number — and `ShapeBench` uses the same convention, so the two tables stay comparable.
- **Values are one shared `SHARED_VALUE`, never `i + 1`.** An `Integer` outside the cache box is a per-entry allocation sitting in every column, and it would make the holder look cheaper than it is.

Both exclusions are the point of the table, not a shortcut: this prices the **storage**, not the data.

## The two extra legs, and why they are separate

| leg | cells | question |
| --- | --- | --- |
| `populateLazy` | `populateLazyHolderBare`, `populateLazyHm` | What is presizing worth? `KeyValueArrHashed( 0 )` allocates nothing until the first put, so the lazy holder is the shipped behaviour and `populateHolderBare` is the presized one — the delta is exactly what presizing buys, or costs. |
| `refill` | `refillHolderBare`, `refillLhm` | Does pooling a scope pay for itself? `reset()` clears in place, so a refilled holder starts at the capacity it already grew to, and `clear()` + refill is the same shape for a `LinkedHashMap`. Both targets are built full at trial and end full, so the first refill is the same shape as the hundredth. |

`refillHolderBare` reads **bare** because it is: only unbound scopes reach the pool, and `reset()` clears `synced`, so the state a pool hands back is unbound. The trial setup binds then resets precisely to produce that state.

There is no `refillChm` / `refillHm` pair. A concurrent map's pool behaviour is a policy question, not a measurement one, and inventing a cell for it would assert a policy nobody has chosen.

## What this cannot tell you

- **Whether population is on the hot path.** These are per-invocation averages, not per-call frequencies. A scope built once per page and reused a thousand times is not a per-call construction; `CascadeBench` is where that question lives.
- **Allocation, in this capture.** `populate` is the leg where allocation *is* the story, but the gate leg runs without `-prof gc` and the reporter does not print an alloc column — see the allocation note in `SHAPE-MATRIX.md`. Read `gc.alloc.rate.norm` out of the raw capture by hand when a population verdict hangs on it.
- **Growth, mixed in.** Presized columns never grow at `size`; `populateLazy*` do, deliberately. Keep the two legs separate — a lazy number and a presized number in one column would average two different mechanisms.

## Commands

```sh
./ci/gate.sh gate populate       # build from nothing, every column
./ci/gate.sh gate populateLazy   # presized vs lazy
./ci/gate.sh gate refill         # pooled refill vs cold build
```
