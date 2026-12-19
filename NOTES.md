# Notes gathered during the experiments

## Summary

- Starting configurations are EXACT for all mutants ([details](#starting-configurations))
- Threshold sweep: the baseline never goes below 6.5 s TTC, so the pool-loss rule cannot set the
  TTC threshold. Chosen: TTC 1.5 s, TG 0.8 s front and 0.5 s rear, rear only after an ego lane
  change ([details](#threshold-sweep-for-the-ttc-and-tg-oracles))
- Draw strategies: random, grouped-equal and grouped-weighted, each drawing the whole pool; how they
  work and how the code computes them exactly ([details](#draw-strategies))
- v2 accidents are lane-change collisions that the own-lane TTC and TG do not see beforehand
  ([details](#v2-accidents-and-the-dangerous-distance-oracles))
- Lane-change values (P7): why no geometric metric sees a near-miss of these accidents, and what is
  recorded instead ([details](#lane-change-values-and-the-lc-oracle))

## v2 accidents and the dangerous-distance oracles

Export of 9 December 2026 (`postEvaluation/mutant_failures`, 1,171,875 scenarios × 507 mutants and the
baseline):

- G0 has 33 kill pairs, in 5 scenarios (835448, 851073, 991698, 1007323, 1085448), from 9 mutants
  (ids 7, 8, 12, 204, 332, 334, 503, 505, 507). The baseline has no accident. A G0 tree has almost
  nothing to learn from this.
- Every accident happens at 1.9 s, and every run with one has exactly one ego lane change. In the same
  runs the minimum front TG is 2.25 to 3.0 s and the minimum rear TG after the lane change is 2.91 s, far
  above any threshold.
- Why: `sampleEgoSurroundingDistances` ignores a vehicle that overlaps the ego longitudinally on the ego's
  own lane. An ego that changes lanes next to a vehicle beside it therefore never shows a short own-lane
  gap. In the tick before the change, that vehicle sits in a diagonal cell with distance 0.
- Consequence for the dangerous-distance trees (D27): they use the own-lane columns only. A tree trained
  on them may not point to these 5 crashes when scored on G0, which is itself a result: near-misses on
  the ego's lane do not precede these accidents.
- Considered and dropped: extra columns for the target-lane gap in the tick before a lane change. For
  ordinary gaps they repeat the existing front and rear-after-lane-change columns one tick earlier.
  Merging onto a car beside the ego is practically always a collision, which G0 already records.

## Lane-change values and the LC oracle

Analysis of 17 December 2026 (`sumoData/fcdReplay/`, e.g. `scenario_835448_mutant_325`). All accidents follow
one chain. The ego drives on lane 2, a slow car beside it on lane 1 and a faster car beside it on lane 0. The
slow car moves right (1.7 s), so lane 1 is free, and in the next tick the ego and the lane-0 car both move into
lane 1.

- **No geometric near-miss exists.** SUMO lane changes take one step, and SUMO drivers never change into an
  occupied spot. If the lane-0 car does not move in the very same tick, the two cars never get close. TTC, TG,
  PET or a 2D distance therefore light up only in the collision tick, which G0 already records.
- **What is recorded instead (P7, `LaneChangeClearance`).** At every ego lane change, from the tick before it:
  the clearance and time gap to the target lane, and to the far lane beyond it. The far value is 0 in every run
  in which the ego changes lanes next to a far-lane car, whether or not that car moves too. The baseline's
  supervisor corridor keeps far-lane cars 10 m behind and 15 m ahead (bumper clearance), so the baseline should
  stay above 10 m. The sweep checks this after the re-evaluation.
- **Blinkers.** `Vehicle.signals` holds SUMO's blinker bits. `min_lc_far_signal_gap_m` counts only far-lane cars
  signalling toward the target lane (an intent conflict), and `min_cut_in_signal_*` counts cars next to the ego
  signalling toward its lane. Checked on 18 December 2026 with `runManualReplay` on
  `scenario_835448_mutant_325`: the lane-0 car (sporty_1) shows **no** blinker in any tick before it moves, so
  `min_lc_far_signal_gap_m` stays NULL in the accident run while `min_lc_far_gap_m` is 0. SUMO's blinkers are
  visible only for a vehicle that wants to change and is blocked for a while (fast_1 signals left from 0.6 to
  0.9 s). The signalled columns are recorded but do not detect this hazard; the `lc` oracle therefore uses the
  unsignalled far clearance (rear mode `always`).
- **Replay check (same day).** Mutant 325: `lc_far_gap_m = 0` and `lc_far_tg_s = 0` at 1.9 s, target lane 72.5 m
  free; front TTC and TG 0 at the accident tick (before: missing and 2.62 s). Baseline in the same scenario: it
  stays on lane 2 for the whole run, so every `lc_*` value is NULL, no violation. The cut-in values are the same
  in both runs (62.4 m, fast_1 behind), as expected for a value that depends mostly on the scenario.
- **Overlaps are 0.** A car whose box overlaps the ego's now gives distance 0 on the ego's own lane too
  (before: dropped, so the front TG read 2.6 s at the accident tick). The start features give beside cars a
  TTC and TG, 0 when they overlap.

## Starting Configurations

In all 196,608 starting scenarios, every mutant starts from the EXACT same state: the same
vehicles, each on the same lane, at the same front and back bumper positions, with the same speed,
and at the same first tick. Values are compared exactly, without rounding. Acceleration and vehicle
type are not compared: the first tick's acceleration already reflects the (possibly mutated) ego's
first decision, and the ego's type is `ego` or `mutant` depending on the run.

The check used the script `scripts/tick_evaluation/check_starting_scenarios.py`, which now lives
only on the branch `tick-evaluation`. It reads the per-tick table `metric_failed_monitors`, which
has since been dropped, so it cannot be rerun on the current data. This is the result from
6 November 2026:

```
python3 scripts/check_starting_scenarios.py
```

```
======================================================================
Starting ticks checked:     34,603,008 (of up to 34,603,008 combinations)
Scenarios checked:          196,608
Scenarios with deviations:  0
Report written to starting_scenario_check.json (4.8 min)
```

Run metadata (no options were passed, so all options are at their defaults):

| Setting                     | Value                                                                                    |
|-----------------------------|------------------------------------------------------------------------------------------|
| Script version              | commit `329634b`                                                                         |
| Database                    | `postgresql://stars:stars@ls14-sting1.cs.tu-dortmund.de:5432/stars` (hard-coded)         |
| Compared fields per vehicle | `lane`, `front`, `back`, `speed` (plus vehicle set and first tick number)                |
| `--tsc-id`                  | all (the database contains 1 TSC, id 1)                                                  |
| `--run-id`                  | all (the database contains 1 evaluation run, id 1)                                       |
| `--decimals`                | none (exact comparison)                                                                  |
| `--workers`                 | half the CPU cores of the machine                                                        |
| `--chunk-size`              | 64 scenarios per worker query                                                            |
| `--max-scenarios`           | none (all 196,608 scenarios)                                                             |
| `--max-printed`             | 20                                                                                       |
| `--max-members`             | 10                                                                                       |
| `--json-output`             | `starting_scenario_check.json`                                                           |
| Data size                   | 196,608 scenarios x 176 mutants x 1 TSC x 1 run = 34,603,008 starting ticks, all present |

## Threshold sweep for the TTC and TG oracles

Step A.2a of `docs/test-bed-plan.md`, run on 18 November 2026 (commit `4592f03`, default options,
`max_pool_loss = 0.05`). Input: `scenario_mutant_outcomes`, complete (196,608 scenarios x 176
controllers = 34,603,008 rows). Results in `postEvaluation/threshold_sweep/` (`sweep.csv`,
`chosen.json`); the run took about 21 s.

```
python3 scripts/threshold_sweep.py
```

This run used the Python version of the sweep (and the SQL script for the table). Both were later
ported to Kotlin with the same logic: `./gradlew buildScenarioMutantOutcomes --args="--scope=all"`
and `./gradlew runThresholdSweep`. The Kotlin sweep reads the table directly instead of a Parquet
cache. The evaluation worker now writes `scenario_mutant_outcomes` itself, so the
`buildScenarioMutantOutcomes` task exists only on the branch `tick-evaluation`.

- **Baseline:** no accidents. Its smallest front and rear TTC over all runs is 6.5 s, the value at
  tick 0 (the start gap is about 55 m in every scenario). So the baseline violates no TTC threshold
  in the grid (1 to 4 s), and the rule simply takes the top of the grid (4.0 s). The rule does not
  decide the TTC threshold; any value below 6.5 s removes no scenario.
- **TG front:** the baseline violations all follow a baseline lane change. 0.7 s removes 3.4%;
  0.9 to 1.2 s remove 5.09% (just above the limit), so 0.7 s is chosen. The pool loss rises in
  steps, not smoothly.
- **TG rear:** `always` at 0.5 s removes 1.2%, and only 54 of those 2,421 scenarios follow a
  baseline lane change; at 0.7 s it jumps to 8.9%. `after_lane_change` removes nothing at 0.5 s
  and 6.5% at 0.7 s; the baseline's smallest rear TG after its own lane change is 0.64 s (it
  checks only 15 m behind). 0.5 s is chosen in both modes.
- **Combined (front 0.7 s, rear 0.5 s):** pool loss 4.6% (`always`) or 3.4% (`after_lane_change`).
- **Mutants (descriptive only):** 18 mutants are killed by G0. For TTC, 9 are killed by front
  1.5 s, and 34 to 36 by front and rear 4.0 s combined. For TG, 76 (`after_lane_change`) to 96
  (`always`) are killed at front 0.7 s and rear 0.5 s. No mutant is killed in more than 90% of
  the scenarios. The Jaccard overlap of the kill pairs with G0 is 0.30 for TTC front 1.0 to 1.5 s,
  0.15 to 0.26 for the TG combinations, and about 0.002 for the rear TG after a lane change.
- AiPilot (outside check, not in the mutant numbers) has 9,392 accidents.
- **Chosen (Till, 18 November 2026; D12 to D14 in the plan):** TTC 1.5 s front and rear, TG 0.8 s
  front and 0.5 s rear, rear only after an ego lane change. The 0.8 s value is between the grid
  points, so it was checked separately on the cached table. The baseline's front-TG violations
  between 0.7 and 0.9 s sit at two values: 0.795 s (596 scenarios) and 0.808 s (2,766 scenarios).
  So 0.8 s removes 3.7% of scenarios, and anything from 0.81 s to 0.9 s removes 5.1%. With rear
  0.5 s after a lane change, TG kills 100 mutants at 0.8 s, against 76 at 0.7 s and 93 at 0.9 s
  (0.9 s removes more scenarios from the pool).

## Draw strategies

Steps D and E of `docs/test-bed-plan.md`, implemented in `postEvaluation/startScenarioDraws/`
(`./gradlew runStartScenarioDraws`). Decisions: D10 (the whole pool is drawn), D25 (no greedy), D26
(grouped-equal keeps its class order).

### Terms

- **Pool:** the valid scenarios of a tree run (scenarios where the baseline violates the oracle are
  removed).
- **Classes:** the leaves of the tree. Every pool scenario belongs to exactly one class.
- **Training mutants** set the class weights of grouped-weighted. **Scoring mutants** are measured.
  In the condition `full` both are the same set.
- Every strategy draws the **whole pool**, each scenario exactly once, without replacement.
- **Time to kill** of a scoring mutant: 1 + the position of the first drawn scenario that kills it.
  A scenario can kill several mutants at the same draw.
- **Suite-size curve:** number of scoring mutants with time to kill <= n, for n in 1, 5, 10, 20, 30,
  50, 80, 100, 200, 300, 500, 800, 1000 and 2000.
- Every strategy runs 100 **repetitions**. Repetition `k` of a strategy uses its own random stream,
  derived from `--seed`, the strategy's fixed `seedStream` and `k`, so the results do not depend on
  the number of threads or on which strategies run together.

### Example used below

Twelve scenarios in four classes, and three mutants (training = scoring):

| Class | Scenarios | Kills |
|-------|-----------|-------|
| A | s1, s2, s3, s4 | s2 kills m1 |
| B | s5, s6, s7 | s6 kills m2 |
| C | s8, s9, s10 | s9 kills m2, s10 kills m3 |
| D | s11, s12 | nothing |

The **relevant** scenarios are those that kill some mutant: s2, s6, s9 and s10. A time to kill only
depends on where these four end up; the other eight scenarios only take up places. The code
therefore never builds the full draw order. It computes positions for the relevant scenarios only,
from exactly the distribution the full draw would give. The unit tests in `DrawStrategiesTest`
compare every strategy against a literal implementation that builds the full order.

### Random

Draws the pool in a uniformly random order.

**Example.** One repetition puts s6 at position 1, s9 at 5, s2 at 8 and s10 at 11 (0-based). Then:

- m1 (killed by s2): time to kill 1 + 8 = 9
- m2 (killed by s6 and s9): 1 + min(1, 5) = 2
- m3 (killed by s10): 1 + 11 = 12

**How the code computes it.** In a uniform permutation of N scenarios, the positions of the K
relevant scenarios are K distinct positions drawn uniformly from 0 to N - 1, in random order. The
code draws them directly (Floyd's algorithm for K distinct values, then a shuffle) and assigns them
to the relevant scenarios. Nothing is drawn and then checked for a hit.

**Check.** The expected time to kill of a mutant with k killing scenarios is (N + 1) / (k + 1): here
13 / 2 = 6.5 for m1 and m3, and 13 / 3 = 4.33 for m2. A unit test checks this.

### Grouped, equal

Round robin over the classes. Each repetition shuffles the class order **once** and keeps it for all
rounds (D26). Each round takes one scenario from every class that still holds scenarios, in that
order; within a class the scenario is uniform among those not drawn yet. An empty class drops out.

**Example.** One repetition draws the class order C, A, D, B and these orders within the classes:
A: s3, s2, s1, s4; B: s6, s5, s7; C: s10, s8, s9; D: s12, s11.

| Round | Classes still holding scenarios | Drawn | Positions |
|-------|---------------------------------|-------|-----------|
| 0 | C, A, D, B | s10, s3, s12, s6 | 0 to 3 |
| 1 | C, A, D, B | s8, s2, s11, s5 | 4 to 7 |
| 2 | C, A, B (D is empty) | s9, s1, s7 | 8 to 10 |
| 3 | A | s4 | 11 |

Times to kill: m3 = 1 (s10), m2 = 4 (s6; s9 comes later), m1 = 6 (s2).

**How the code computes it.** A scenario with rank r in its class (its place in the class's shuffled
order) is drawn in round r. Before round r, every class has given min(size, r) scenarios. Within the
round, the scenario's offset is the number of classes that come before its class in the class order
and still hold scenarios (size > r). A Fenwick tree over the class order counts those, removing
classes as they run empty. For s9 (rank 2 in C): min(4, 2) + min(3, 2) + min(3, 2) + min(2, 2) = 8
scenarios come before round 2, and no class that is still active in round 2 precedes C, so s9 is at
position 8.

**Why one order per repetition.** A new class order in every round gives every mutant the same
time-to-kill distribution: a mutant's time to kill is decided in the first round that holds one of
its killing scenarios, and within one round both variants use a uniformly random order of the active
classes. Mean and median per mutant, and the mean suite-size curve, are therefore the same. With one
order per repetition, though, a class that comes first keeps that advantage in every round, so the
outcomes within a repetition are correlated and the spread across repetitions is wider. One
repetition then models one test campaign that picks an order of the leaves once and cycles through
it.

### Grouped, weighted

Every draw picks a class with probability proportional to its weight, then a uniform scenario of it
that has not been drawn yet. It is not a round robin: the same class can be picked many times in a
row.

- **Weight:** killed (scenario, training mutant) pairs in the class / class size, i.e. the average
  number of training mutants one scenario of the class kills. It is not the share of killing
  scenarios and can exceed 1.
- The weight is fixed per class for the whole repetition; it is not recomputed while the class
  empties.
- Classes with weight 0 are never picked while a class with a positive weight still holds
  scenarios. After that, every remaining class gets the same probability per draw (equal per
  class, not per scenario), so that the whole pool is drawn (D10).

**Example.** Weights: A = 1/4 = 0.25, B = 1/3 = 0.33, C = 2/3 = 0.67, D = 0. The first draw picks C
with probability 0.67 / 1.25 = 53%, B with 27%, A with 20% and D never. Within the classes the orders
are the same as above. One repetition:

| Draw | Picked class | Scenario | Effect |
|------|--------------|----------|--------|
| 1 | C | s10 | m3 killed, time to kill 1 |
| 2 | C | s8 | |
| 3 | B | s6 | m2 killed, time to kill 3 |
| 4 | C | s9 | C is empty; now A has 0.25 / 0.58 = 43%, B 57% |
| 5 | A | s3 | |
| 6 | B | s5 | |
| 7 | A | s2 | m1 killed, time to kill 7 |

Here all mutants are killed after seven draws. Had the draw continued, A and B would be drawn with
their fixed weights until both are empty, and then D.

**How the code computes it.** There is no closed form, so the code simulates the class picks: the
order within every class is shuffled up front, a Fenwick tree over the weights picks a class in
logarithmic time, and emptied classes are removed. The simulation stops as soon as every scoring
mutant is killed, usually long before the pool is used up.

### Reading the comparison

Random is the baseline. If the leaves separate killing scenarios from harmless ones, grouped-weighted
reaches many kills with far fewer draws than random. Grouped-equal shows whether spreading the draws
over the leaves helps even without weights. The weights use only training mutants and the time to
kill only scoring mutants, so in a train/score split the comparison measures how well a grouping
generalizes to mutants it was not built from.
