# Rare-kill mutants and the speed-grid scenario set: plan

Status: decided with Till on 2026-11-26 (D15 to D21). This plan extends `docs/test-bed-plan.md`. Values marked
"Proposed" are defaults: implement them as parameters and log the value used. Section 6 lists the order of work.

## 1. Problem

With the accident oracle (G0), the 174 mutants of the first experiment fall into three groups. Drawing scenarios at
random already kills the frequent group within a few draws, so a comparison with grouped drawing says little.

| Group | Mutant numbers | Share of scenarios with an accident | Code site in `Autopilot.kt` |
| --- | --- | --- | --- |
| Frequent (12) | 6, 111, 115, 128, 132, 147, 152, 157 | 17 to 29% | final speed command (`clampSpeedWithAccelLimits`) |
| | 9, 18, 146, 154 | 18 to 29% | lane index `baseLaneIndex + chosenDir` and `chooseDirection` |
| Rare (6) | 12, 13, 33, 34, 164, 167 | 0.03 to 0.1% | the side-corridor check `areAllLanesOnSideFree`, or how it is combined with `isTargetDirectionFree` |
| Never (156) | all others | 0 | sites where a second computation covers the same hazard |

Source: `postEvaluation/kill_matrices/kill_rarity.json`. That file lists database ids. Id 1 is the baseline, and
ids 2 and up follow the iteration order of `AutopilotMutants.byIndex`.

Target (D15): every mutant has an accident in at most 0.001% of the scenarios.

## 2. Findings

1. **Single points of failure.** The ego runs with SUMO speed mode 0 and lane-change mode 0, so SUMO never corrects
   it. The final speed command and the lane index have no second computation behind them, so a single fault there
   crashes in about a fifth of all scenarios. Where the code is redundant, a fault either never crashes or crashes
   rarely. The six rare mutants each weaken one of two lane-change checks while the other check still works. This is
   the pattern the Autopilot v2 should follow (roadmap item 5).
2. **The old grid is coarse.** Every scenario started with the same 55 m gaps and three speeds. A changed threshold,
   such as a rear gap of 13.5 m instead of 15 m, affects either no scenario or a whole block of grid cells. Rare kills
   need scenarios that differ continuously in gaps and closing speeds.
3. **MutantKraken's `LiteralChangeOperator`** replaces every Double with a uniform value in [0, 1) and every Int with
   a random 32-bit value. It also mutates the last child of the literal's parent instead of the literal itself, so it
   skips, for example, `2.0 * bLead`, `return 0.0` and function arguments.
4. **MutantKraken has no extension mechanism.** The operators are a closed Rust enum. The config file only selects
   from the 15 built-in names, and an unknown name silently resets the whole config to the defaults (all 15
   operators). New operators therefore need a fork (D19).
5. **Runs simulate much longer than they are evaluated.** The simulation loop ends only when the ego leaves the
   2,000 m road (about 68 s), but only the first 4 s are kept. Stopping at the horizon saves about 17× in simulation
   steps. This is an estimate from the code, not a measurement.
6. **The old seeder deleted results.** When the stored scenario count differed from the generated one, it cleared
   `scenario_starting_configurations`, and `ON DELETE CASCADE` then removed every row of `metric_failed_monitors`.
7. **Background vehicles keep their start speed.** The collector sets their speed at placement and never releases it,
   so they can brake but not accelerate. A driver profile therefore changes lane changing and following distance, not
   acceleration.

## 3. Decisions

| # | Decision | Agreed |
| --- | --- | --- |
| D15 | Every mutant has a G0 kill share of at most 0.001% of the scenarios | Till, 2026-11-26 |
| D16 | 10 to 20 times more scenarios; the number of mutants grows by the remaining storage factor | Till, 2026-11-26 |
| D17 | Only (scenario, mutant) outcomes are stored, not ticks | Till, 2026-11-26 |
| D18 | An unmutated vehicle layer (physical limits only) and a layered, fully mutable safety design in `Autopilot.kt` | Till, 2026-11-26 |
| D19 | New mutation operators go into a fork of MutantKraken; the fork stays local for now | Till, 2026-11-26 |
| D20 | Speed grid with position jitter and driver profiles (section 4) | Till, 2026-11-26 |
| D21 | No legacy and new code side by side: the speed grid replaces the old enumeration and reuses the existing names and types. The database is rebuilt from scratch; no old data are used | Till, 2026-11-26 |
| D22 | The rarity target is chased for G0 (accidents) first. TTC and TG are recorded in the same outcome row, so a target for them can be set later without re-running anything | Till, 2026-12-03 |
| D23 | Autopilot v2 is layered as perception, planner, supervisor and an unmutated actuator, and the planner and the supervisor read disjoint sets of libsumo primitives for the other vehicles (section 9) | Till, 2026-12-03 |
| D24 | Perception faults are systematic (present at every tick), not transient. A transient variant stays out of the main mutant pool and, if ever used, needs a miss schedule seeded from scenario and mutant (section 9.5) | Till, 2026-12-03 |

New literal operators (D19):

- **`LiteralOffByOneOperator`.** An Int becomes n−1 and n+1. For a Double, the last written digit changes by one:
  `27.77` becomes `27.76` and `27.78`, `15.0` becomes `14.9` and `15.1`. A config option switches Doubles to ±1.0.
- **`LiteralScaleOperator`.** Each literal is multiplied by (1 − p/100) and by (1 + p/100) for every configured
  percentage p. The default is p = 10.

## 4. Scenario set

### 4.1 Size

The grid has nine cells: three lanes in each of the rows behind, beside and ahead of the ego. The ego sits in the
middle row; each of the other eight cells is empty or holds one vehicle.

The old grid:

| Step | Options | Running total |
| --- | --- | --- |
| Ego lane | 3 | 3 |
| Each of the 8 other cells: empty, calm, normal or speedy | 4⁸ = 65,536 | 196,608 |
| Position in the cell | 1 (centre) | 196,608 |

In general, with E ego speeds and S speeds for the other vehicles, the count is **3 × E × (1 + S)⁸**. The exponent 8
makes every extra speed per cell expensive:

| S | (1 + S)⁸ | E = 1 | E = 3 | E = 9 |
| --- | --- | --- | --- | --- |
| 3 | 65,536 | 196,608 | 589,824 | 1,769,472 |
| 4 | 390,625 | 1,171,875 | **3,515,625** | 10,546,875 |
| 5 | 1,679,616 | 5,038,848 | 15,116,544 | 45,349,632 |
| 9 | 100,000,000 | 300,000,000 | 900,000,000 | 2,700,000,000 |

Enumerating positions is out of reach as well. With P positions per cell, each cell has 1 + S·P states. Already
with S = 4 and P = 3 that gives 9 × 13⁸ ≈ 7.3 × 10⁹ scenarios. Positions are therefore drawn at random, not
enumerated.

### 4.2 Design

- **Speeds** (in km/h).
  - Ego: 80, 100 and 120 (E = 3).
  - Other vehicles: 70, 90, 110 and 130 (S = 4).
  - The two lists interleave, so the speed difference to the ego is always ±10, ±30 or ±50 km/h. All speeds are at
    least 60 km/h, the minimum design speed for the Autobahn (§18 StVO).
- **Enumeration.** Every combination of ego lane, ego speed and cell content is a configuration:
  3 × 3 × 5⁸ = 3,515,625 configurations, about 17.9 times the old grid.
- **Driver profiles.** The vehicle type follows from the speed:

  | Speed (km/h) | Type | vType | Driving style |
  | --- | --- | --- | --- |
  | 70 | `CALM` | `car_calm` | careful |
  | 90 | `NORMAL` | `car_normal` | normal |
  | 110 | `SPORTY` | `car_sporty` | sporty |
  | 130 | `SPEEDY` | `car_speedy` | careless |

  `car_calm`, `car_normal` and `car_speedy` take the following-distance and lane-changing values of the same-named
  types in the former `sumoData/highwayTraffic/vTypesHighway.add.xml` (removed, see git history). `car_sporty` lies halfway between normal and speedy.
  The speed factor is 1 with no spread, so no hidden random factor enters the start state.
- **Maximum speed.** Each vehicle's own maximum speed is its start speed + 10 km/h, the same relation as in the old
  types.
- **Cells.** The rows are the TSC's windows (`tsc/predicates.kt`): behind is 10 to 135 m behind the ego, beside
  within 10 m of it, ahead 10 to 135 m in front of it, each half-open like the TSC predicates. On the road this is
  behind [0, 125) m, beside [125, 145) m and ahead [145, 270) m, with the ego at 135 m.
- **Positions.** Each vehicle except the ego is placed uniformly on the 0.1 m grid inside its cell. Each draw is
  seeded from the configuration and the draw index, so the scenario set can be regenerated exactly.
- **Start conditions.** Between consecutive vehicles on a lane (the ego included), the bumper gap must be at least
  10 m and the time to collision at least 4 s; otherwise the lane is drawn again. With the speeds above the worst
  closing speed is 60 km/h, which needs a bumper gap of at least 66.7 m.
- **Position draws per configuration.** Draw 0 of a configuration places every vehicle at its cell centre. The
  centres of neighbouring rows are 72.5 m apart (67.5 m bumper to bumper, at least 4.05 s at 60 km/h), so with the
  speeds above every configuration satisfies the start conditions at the centres. This is why the ahead and behind
  windows reach 135 m: at the earlier 100 m the centres were 55 m apart (bumper to bumper), too short for closing
  speeds of 50 km/h and more. With other speeds, a draw-0 lane whose centres violate the start conditions is drawn at
  random instead, seeded like the other draws. On top of that, `additionalPositionDraws` (K, defaults to 0) further draws place the vehicles at a random
  position inside the cells each; draw k is redrawn if it equals an earlier draw of the same configuration. The
  nine configurations without other vehicles exist only once (there is nothing to vary for them).

  | K | Scenarios |
  | --- | --- |
  | 0 | 3,515,625 |
  | 1 | 7,031,241 |
  | 2 | 10,546,857 |

  Raise K only after the benchmark (roadmap item 4).

### 4.3 Storage

The scenario index is `enumerationIndex = j · N₀ + c`, with configuration c and N₀ = 3,515,625 configurations. Each
row stores, per cell, the vehicle type (`null` for an empty cell), the position and the speed, plus
`enumerationIndex` and `positionDrawIndex`. A fresh table is filled in index order, so the first N₀ rows hold every
configuration once. The seeder never clears the table. When the table is not empty, it resumes after the last stored
index.

## 5. Proposed defaults

| Parameter | Default | Where |
| --- | --- | --- |
| Ego speeds | 80, 100, 120 km/h | `--egoSpeeds` |
| Other speeds | 70, 90, 110, 130 km/h | `--otherSpeeds` |
| Type per speed | 70:CALM, 90:NORMAL, 110:SPORTY, 130:SPEEDY | `--types` |
| Additional position draws per configuration K | 0 | `--additionalPositionDraws` |
| Minimum start gap | 10 m | `--minStartGap` |
| Minimum start TTC | 4 s | `--minStartTtc` |
| Maximum speed above start speed | 10 km/h | `MAX_SPEED_ABOVE_START_SPEED_KMH` |
| `car_sporty` | tau 0.95, minGap 2.35, sigma 0.525, lcKeepRight 1.75, lcStrategic 1.25, lcCooperative 0.875, lcSpeedGain 1.125, lcAssertive 1.125 | `sumoData/experiment/vTypes.add.xml` |
| Literal scale percentages | 10 | MutantKraken config `literal_scale_percents` |
| Off-by-one for Doubles | last written digit | MutantKraken config `literal_off_by_one_mode` |
| Screening target | kill share ≤ 1e-5 | roadmap item 7 |
| Screening samples and test | 20,000 and 200,000 scenarios; one-sided binomial test, α = 0.01 | roadmap item 7 |
| Supervisor worst-case deceleration | 9.0 m/s² other vehicle, 7.0 m/s² ego | Autopilot v2, section 9.4 |
| Supervisor reaction allowance | one step (0.1 s) | Autopilot v2, section 9.4 |
| Supervisor rear-gap limit | 3.0 m/s² required deceleration for the follower | Autopilot v2, section 9.4 |
| Perception fault model | systematic misses only (D24); none beyond the existing operators, `PerceptionDropOperator` only if item 7 needs it | Autopilot v2, section 9.5 |

## 6. Roadmap

The items are listed in order. Items 2 and 3 do not depend on each other.

| # | Item | Depends on | Acceptance |
| --- | --- | --- | --- |
| 1 | Rebuild the database from scratch; the seeder never clears a table | – | Seeding a non-empty table resumes or fails, never deletes |
| 2 | Speed-grid seeding with jitter and driver profiles (section 4) | 1 | 3,515,625 rows for the defaults; the same seed gives the same rows; all start conditions hold |
| 3 | MutantKraken fork with `LiteralOffByOneOperator`, `LiteralScaleOperator` and four fixes (section 7) | – | Tests pass in Docker; generated mutants compile; two runs give the same registry |
| 4 | Runtime: stop each run at the 4 s horizon, store one outcome row per run directly (`ScenarioMutantOutcomeMetric`, no per-tick table — superseding the originally proposed `ALL`/`TICK0`/`NONE` tick-capture modes, dropped by explicit decision), record controller errors instead of stopping the worker, benchmark. The chunk size stays the hard-coded 200 of `CreateChunkJobs.kt` (Till, 2026-12-03: the current value is fine; `ChunkJobSeeder` already takes it as a parameter if that changes) | 2 | Same outcomes as a full-length run on a sample; time per run measured and written to `NOTES.md` |
| 5 | Autopilot v2: an unmutated `VehicleActuator` that applies physical limits only, plus perception, planner and supervisor stages in `Autopilot.kt`, each with its own queries, so that every hazard is covered by two independent checks (design in section 9) | 4 | The baseline has no accident on a 20,000-scenario sample; the twelve frequent fault patterns, applied by hand to the v2 code, are measured |
| 6 | Generate the mutants from Autopilot v2 with the fork; give `AiPilot` a reserved index (175 collides with more than 174 mutants) | 3, 5 | All mutants compile; the registry is deterministic |
| 7 | Pilot run and screening: run all mutants on 20,000 and then 200,000 sampled scenarios; drop a mutant when a one-sided binomial test rejects "kill share ≤ 1e-5" at α = 0.01 (at least 3 or at least 7 kills); report per operator | 4, 6 | Enough rare, killable mutants per operator for the "by operator" condition (D5); otherwise return to item 5 |
| 8 | Full run, then steps A to E of `docs/test-bed-plan.md` | 7 | As in `docs/test-bed-plan.md`; thresholds and TSC class counts are measured again |

## 7. MutantKraken fork

The fork is based on `JosueMolinaMorales/mutant-kraken` v0.1.6 (MIT), on branch `stars-operators`, which is pushed
to `tillschallau/mutant-kraken`. `Dockerfile_Mutation` takes the checkout as the named build context
`mutant-kraken`, so any path works; on the development machine it is `../../tillschallau/mutant-kraken` relative to
this repository, while `README.md` documents the `../mutant-kraken` layout for a fresh clone.

- **Both new operators** act on Int, Long and Double literals wherever they occur. They keep the source suffixes and
  wrap negative results in parentheses.
- **The fixes:**
  - The remove operators delete the token instead of writing the text `RemoveOperator`.
  - The mutants are written in a fixed order.
  - `mutations.json` contains each mutant's id and file name.
  - An unknown operator name stops the tool instead of falling back to all operators.
- **In this repository,** `scripts/create_mutants.sh` maps each mutant file through `mutations.json`, and
  `mutantkraken.config.json` mutates only `Autopilot.kt`.

## 8. Status (2026-12-03)

Roadmap items 1 to 3 are implemented, item 4 up to its benchmark; items 5 to 8 are open.

- **Seeding (items 1 and 2).**
  - `./gradlew prepareDatabaseAndSeedWithScenariosAndMutants` seeds the speed grid. The generator arguments of
    section 5 can be passed with `--args`, and `--dryRun=true` generates the scenarios without a database.
  - With the defaults it generated 3,515,625 scenarios, all ids unique. 25.8% of the lane draws were redrawn by the
    start conditions. The smallest start gap and time to collision were 10.00 m and 4.00 s.
  - Seeding into a local PostgreSQL 16 took 261 s, and the table needs 2.1 GB including indexes.
  - A rerun skips a complete table, continues an interrupted one with identical rows, and refuses a table filled
    with another configuration.
- **Runtime (item 4).**
  - The outcome row per (scenario, mutant) is written directly by `ScenarioMutantOutcomeMetric`.
  - `runGeneratedScenario` now stops stepping at `maxLengthOfScenarioInSeconds` instead of simulating until every
    vehicle has left the 2,000 m road and then discarding everything past the horizon. The kept ticks are the same
    (the horizon tick is still captured and then dropped by the existing filter), and every run reloads SUMO with
    `--seed 1`, so an early stop cannot shift a later run's random stream. A `null` horizon keeps the full-length
    run for the manual-testing and FCD-replay entry points.
  - A controller that throws no longer ends the worker: the throw is caught per tick and the run is abandoned
    there, so its outcome row covers only the ticks before the throw, while the chunk's remaining scenarios still
    run. Nothing in the v1 controller can actually raise (all arithmetic is on Doubles, and there is no indexing or
    integer division), so this is a safety net for the larger v2 controller; it therefore gets no table or column of
    its own — the worker appends one line per failing run to its chunk job's existing `error_text` and still marks
    the job done. Whether a thrown controller counts as a kill or disqualifies the mutant is an item-7 question.
  - Any other per-chunk failure in the evaluation worker requeues the chunk (three attempts, then `FAILED`) instead
    of killing the worker process.
  - The first full run (started 2026-12-03) ran its hosts out of memory: the worker processes grew beyond their
    6 GiB heap until the kernel's OOM killer killed them one by one (from about 21 h into the run), the hosts
    became unreachable over SSH, and by 50% only 52 of about 141 workers were left. Each killed worker's chunk
    stayed `RUNNING` (103 such jobs), and the launcher restarted none of them. The run was paused on 2026-12-07
    by setting the `PENDING` jobs to `FAILED`. Since then:
    - every worker retires itself after `--maxChunksPerWorker` chunks (default 1,000) or, between two chunks,
      above `--maxWorkerRssMib` resident memory (default 10,240 MiB), and is replaced by a fresh process;
      recycling changes no outcome, since every run reloads SUMO with the same seed;
    - `RunEvaluation` starts no more workers than fit into `(total memory - --reservedMemoryMib) /
      --maxWorkerRssMib` (default 32,768 MiB reserved), replaces crashed or killed workers, logs each exit as it
      happens, and gives a slot up only after five crashes in a row within 10 minutes of start-up;
    - every 5 minutes it returns `RUNNING` jobs claimed more than `--staleJobMinutes` ago (default 30) to the
      queue, or marks them `FAILED` after three attempts;
    - the outcomes of a chunk are written in one transaction instead of one per run, and the worker no longer
      prints a line per run.
  - Open: the benchmark (same outcomes as a full-length run on a sample, time per run in `NOTES.md`).

- **Autopilot v2 (item 5).**
  - `VehicleActuator.kt` holds the unmutated layer: ego-state reads, the speed clamp (one step's acceleration and
    deceleration, `[0, maxSpeed]`, a non-finite command treated as no command) and the lane clamp (a change only to
    a lane that exists, via `HighwayLane`). Its limits are physical, not comfortable: 2.6 m/s² acceleration,
    9.0 m/s² emergency braking, 69.4 m/s top speed.
  - `Autopilot.kt` holds the mutable stages: `perceiveForPlanner` (`getLeader`, `getNeighbors`),
    `perceiveForSupervisor` (`getIDList`, `getRoadID`, `getLaneIndex`, `getLanePosition`, `getSpeed`), `plan` and
    `supervise`. The supervisor only restricts: a speed ceiling, a brake floor below that ceiling, and a veto on the
    lane intent.
  - `SafetyCheckCounters.kt` counts, per hazard check, how often it ran and how often it constrained the decision
    (section 9.6). Not mutated either.
  - `scripts/create_mutants.sh` now imports every `tools.aqua.stars.sumo` type a mutant still mentions, not only
    `Mutant`, since the layered controller references the actuator, the command and state types and the counters. A
    repackaged copy of the current `Autopilot.kt` compiles in `tools.aqua.stars.sumo.mutants`.
  - `MutantSimulationTest` drives the baseline and every generated mutant for 5 s in a live SUMO run: all commands
    reach the ego, none throws, and each controller acts (its speed or its lane changes). In that scenario the
    baseline leaves its slow leader by an immediate lane change and accelerates to its cruise speed.
  - Open: the baseline's accident share on a 20,000-scenario sample, the parameter defaults of sections 9.4 and 5
    (first cuts that the first sample run will revise), and the twelve frequent v1 fault patterns, which still have
    to be applied by hand and measured.

- **MutantKraken fork (item 3).**
  - Five commits on `stars-operators`: the two operators, then one commit for each fix. 109 unit tests pass in
    `rust:1-bookworm`; the Gradle test needs a JDK and is skipped there.
  - With `sumo/mutantkraken.config.json`, the current `Autopilot.kt` yields 362 mutants: 144 arithmetic,
    19 unary removal, 11 logical, 122 off by one and 66 scale.
  - All 362 compile, and two runs give the same registry.
  - These mutants are not registered in this repository. They were only generated to test the fork, because the
    mutants for the study come from Autopilot v2 (item 6).

## 9. Autopilot v2 design (roadmap item 5)

Status: the layering is D23; everything marked "Proposed" below is a default to implement as a parameter and log,
not a settled value.

### 9.1 Hazards to cover

D18's rule is that every hazard is covered by two independent checks, which is only checkable once "every hazard"
is written down. These are the ways the ego can collide inside the 4 s horizon. H1 to H5 each need two checks;
H6 is an actuator invariant instead, because a command that cannot be executed is not a driving decision.

| # | Hazard | v1 coverage | Independent in v1? |
| --- | --- | --- | --- |
| H1 | Rear-end into the leader on the ego's own lane | `desiredSpeedAcc`'s follow proposal and `safeSpeedKinematic`'s `vSafe` | No. Both read the same input (`getLeader`), are combined inside one function and leave through `clampSpeedWithAccelLimits`, the single site behind the twelve frequent mutants |
| H2 | Cut-in: the ego enters a lane where a vehicle is too close ahead or behind | `isTargetDirectionFree` (`getNeighbors`, blocking bits) and `areAllLanesOnSideFree` (own scan over `getIDList`) | Yes, and this is where the six rare mutants sit. It is the pattern to generalise |
| H3 | Simultaneous merge: the ego and another vehicle enter the same lane from both sides | `areAllLanesOnSideFree` only | No |
| H4 | The ego squeezes in front of the rear vehicle on the target lane | `isTargetDirectionFree`'s behind query and the side corridor's back window | Partly |
| H5 | The follower on the ego's lane rear-ends it because the ego brakes harder than it needs to | nothing | No |
| H6 | A command the road cannot take: lane index out of range, negative speed, acceleration beyond the vehicle's limits | lane index guarded against `< 0` only, not against the top lane | Moves into the unmutated actuator |

### 9.2 Layers

| Layer | File | Mutated | Reads | Writes |
| --- | --- | --- | --- | --- |
| Perception (one per consumer stage) | `Autopilot.kt` | yes | the primitives of its own stage (9.3) | an explicit scene: own-lane leader and follower, and the six neighbour cells |
| Planner | `Autopilot.kt` | yes | planner perception | a desired speed and a lane intent |
| Supervisor | `Autopilot.kt` | yes | supervisor perception | a speed ceiling and a veto on the lane intent; never a higher speed and never a lane change of its own |
| Actuator | `VehicleActuator.kt` | **no** | ego state, the stage outputs | the libsumo commands, clamped to the physical limits (H6) |

The actuator lives in its own file, and `sumo/mutantkraken.config.json` excludes files by name, so
`VehicleActuator.kt` and `SafetyCheckCounters.kt` are listed in its `ignore_files` pattern. Every other file of the
package is mutated, so a new unmutated helper has to be added there as well (acceptance of roadmap item 6).

### 9.3 Input split

Independence means a mutation in one stage cannot corrupt the other's picture of the scene, so the two stages
rebuild that picture from different primitives:

| Stage | May call, for the other vehicles |
| --- | --- |
| Planner | SUMO's relational queries: `getLeader`, `getNeighbors`, and `getSpeed` of the ids these return |
| Supervisor | raw geometry only: `getIDList`, `getRoadID`, `getLaneIndex`, `getLanePosition`, `getSpeed`, `getLength` |

The ego's own state (`getSpeed`, `getLaneIndex`, `getLanePosition` of the ego) is shared: there is no second source
for it, and a fault in reading it is an actuator-level question, not a redundancy question. The split applies to the
other vehicles only.

Check assignment, two per hazard:

| # | Planner check | Supervisor check |
| --- | --- | --- |
| H1 | follow law on gap error and relative speed, from the leader query | worst-case braking distance to the nearest vehicle ahead on the ego's lane, found by scanning positions, as a speed ceiling |
| H2 | the target lane's blocking-neighbour query vetoes the lane intent | geometric corridor scan over the chosen side vetoes the lane intent (v1's `areAllLanesOnSideFree`, kept) |
| H3 | no vehicle in the neighbour cells of the far side approaching the same lane | the corridor scan covers every lane on the chosen side, not only the adjacent one |
| H4 | required rear time gap on the target lane, from the behind query | deceleration the rear vehicle would need, computed from raw positions and speeds, against a limit |
| H5 | commanded deceleration stays within the comfort bound unless H1 asks for more | the ceiling may demand harder braking, but never beyond the actuator's physical bound |
| H6 | - | - (actuator invariant) |

### 9.4 The supervisor must not be strictly dominant

This is the one knob that decides whether v2 produces rare kills or only more dead mutants. v1 already has 156
mutants that never kill, because a second computation happened to cover the fault everywhere. If the supervisor's
ceiling is tighter than the planner's wish in every geometry, every planner fault is masked and the same thing
happens again.

The supervisor therefore gets a deliberately coarser model than the planner: worst-case constant deceleration, the
own lane and the target lane only, no relative-speed term, fixed margins. It then covers most of the grid but stays
thin where the closing speed is highest (the ±50 km/h pairs of section 4.2) and the drawn position sits near the
edge of its cell. A planner fault leaks into a collision only there, which is the rare band that the continuous gaps
and closing speeds of the speed grid exist to reach.

Proposed defaults: supervisor worst-case deceleration 9.0 m/s² for the other vehicle and 7.0 m/s² for the ego,
reaction allowance one step (0.1 s), rear-gap limit 3.0 m/s² required deceleration for the follower, no
relative-speed term. All as parameters, logged per run.

### 9.5 Perception faults (Proposed)

Mutating one source expression at a time is not the only fault model worth having. A controller that systematically
misses one neighbour cell (say, the vehicle ahead on the left) is a realistic perception failure, and it is rare by
construction: it can only kill in scenarios that both have a vehicle in that cell and need it, which ties its kills
to a known part of the scenario space and makes grouped drawing against random drawing a sharp comparison.

Two ways to get there, in order of cost:

1. **For free from the existing operators.** Because perception is an explicit stage (9.2) that builds the scene in
   ordinary Kotlin (look-ahead distances, lane-index comparisons, side-bit masks, per-cell filters, the loop of v1's
   `getSideLeaderAhead`), the operators of section 3 already produce cell-level misses: an off-by-one on a side bit
   queries the wrong side, a mutated lane comparison files the front-left vehicle under the wrong cell or drops it,
   a scaled look-ahead literal makes it invisible past some distance. No new operator, no fork change.
2. **A `PerceptionDropOperator` in the fork, only if item 7 finds too few rare mutants.** It replaces one cell
   accessor's result with "nothing seen", giving one mutant per cell and stage (eight cells, two stages), and
   optionally bias variants (distance or speed off by a factor) and staleness (the previous tick's value). It is a
   new operator group, so it also adds a structurally distinct group to the "by operator" condition of D5, which is
   an argument for it beyond rarity.

Either way the layering is what keeps these faults rare rather than frequent: perception is per stage, so a
planner-side miss is still caught by the supervisor's own scene everywhere except the thin region of 9.4.

Decide between the two after the screening of item 7, not before: option 1 costs nothing and may already be enough.

**Systematic, not transient (D24).** A perception fault is present at every tick of the run: the cell is never seen,
rather than missed occasionally. Two reasons, both about this test bed rather than about realism. First, a
systematic miss keeps a mutant's outcome a function of the starting scenario, which is what one kill bit per
(scenario, mutant) and D9's baseline comparison assume; a transient miss needs a schedule of blind ticks, and an
unseeded one would let the same pair kill on one run and not the next. Second, D3 labels starting scenarios only, so
a tree can only explain a kill from the state at tick 0: a systematic fault's kill follows from the tick-0 geometry
(which cells are occupied, at what gap and closing speed), while a transient fault's kill depends on when the blind
tick falls relative to the hazard, which no starting-scenario feature can express and which would enter every tree
as noise. It also sits badly with the 4 s window: a miss every N ticks often never fires in the 42 ticks of a run,
which is rarity by luck instead of rarity by scenario structure.

A transient variant therefore stays out of the main mutant pool. If it is ever wanted as a sensitivity set, its miss
schedule is seeded from the scenario id and the mutant number, the way the position draws of section 4.2 are.

### 9.6 Acceptance

Beyond the acceptance in the roadmap table:

- The baseline has no accident on a 20,000-scenario sample.
- Per hazard, a counter over a sample run shows that **both** of its checks are actually reached, so "two
  independent checks" is measured rather than assumed. A check that never fires in 20,000 scenarios is not
  redundancy, and that hazard needs a different second check.
- The twelve frequent v1 fault patterns are applied by hand to the v2 code and measured; log which stage each one
  lands in and its kill share, target at most 1e-5 (D15, screening in item 7).
