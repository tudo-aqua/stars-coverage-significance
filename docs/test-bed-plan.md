# Test bed from learned scenario classes: implementation plan

Status: agreed with the supervisor on 2026-11-17. This file is the brief for anyone (human or agent)
implementing the next steps. It records what was decided, what is only proposed, and what is still
open. Do not decide open items silently: make them parameters with the suggested default and log
the value used.

Longer rationale, with tables: the protocol document "STARS coverage significance: tree learning and
comparison protocol" (Claude Docs, owned by Till Schallau). The pipeline illustration
`stars-pipeline-and-plan.svg` shows the same plan as steps A to F.

## 1. Goal

Find out whether drawing **starting scenarios** by learned or hand-built classes kills mutants
faster than drawing them at random. The end product is a reproducible test bed: a list of starting
scenario IDs plus the classifier that groups them, which can be run against new autopilot versions.

The earlier attempt (`scripts/decision_tree_g0.py`, `DrawTicksWithDecisionTreeGroupingPostEvaluation`,
now only on the branch `tick-evaluation`) learned on ticks and drew ticks. A drawn tick cannot be re-run: replaying SUMO from a mid-run state
does not reproduce the original run. Starting scenarios can be re-run, because the state at tick 0
is identical for every controller (see `NOTES.md`). Everything below therefore works on starting
scenarios.

## 2. What already exists

| Item | Where | Notes |
| --- | --- | --- |
| Tick table | `metric_failed_monitors` (dropped; its code is on the branch `tick-evaluation`) | One row per run and tick; ticks every 100 ms, at most 41 per run (0.0 s to 4.0 s); a run stops at the first collision |
| Keys | `scenario_config_id`, `mutant_id`, `run_id`, `tick` | 196,608 starting scenarios |
| Accident flag | `monitor_g0_Accidents_failed`, `next_tick_monitor_g0_Accidents_failed` | The other six monitors are **not** used (see decisions) |
| Own-lane front and rear | `surrounding_front_ttc_s`, `surrounding_front_tg_s`, `surrounding_rear_ttc_s`, `surrounding_rear_tg_s` | TTC is NULL when not closing; treat NULL as +infinity |
| Neighbour cells | `surrounding_{front,rear}_{left,right}_{ttc_s,tg_s}` | Used as tree **input** only |
| Ego lane | `ego_lane` | Also needed to detect lane changes |
| Project TSC class | `current_tsc_instance_id` | Read it on tick-0 rows |
| Baseline (unmutated autopilot) | `mutants.mutant_number = -1`, `class_name = 'Autopilot'` | Seeded by `MutantGenerator.seedBaseline()` |
| Mutation operator per mutant | Comment `AUTO GENERATED COMMENT Mutation Operator: <name>` in each `sumo/mutants/AutopilotMutantN.kt` | 144 ArithmeticReplacement, 19 UnaryRemoval, 11 LogicalReplacement (174 mutants in the registry) |
| Accident per pair, not baseline-relative | Materialized view `mutant_scenario_g0_violations` (dropped; branch `tick-evaluation`) | Template for step A |
| Suite sizes, repetitions | `DEFAULT_SUITE_SIZES`, `DEFAULT_REPETITIONS = 100` in `StartScenarioDrawExperiment.kt` | The values of the tick-level pipeline |
| Old tick-level pipeline | Branch `tick-evaluation`: `scripts/tick_evaluation/`, the `tickEvaluation` package | Kept there unchanged; not part of this branch |

## 3. Decisions

### Decided

| # | Decision | Agreed |
| --- | --- | --- |
| D1 | Three kill matrices per (starting scenario, mutant): accident (G0), TTC below threshold, TG below threshold, each "ever during the run" | Supervisor, 2026-11-17 |
| D2 | One tree per oracle, so three trees per run; compared with the two hand-built TSCs (`tsc()` and `tscWithStaticDistances()`); greedy as upper bound (greedy dropped, D25) | Supervisor, 2026-11-17 |
| D3 | Leaf labels are assigned to starting scenarios only, not to ticks | Supervisor, 2026-11-17 |
| D4 | Hyperparameters are searched again in every run, on nested splits; several upper bounds on the number of leaves are tried | Supervisor, 2026-11-17 |
| D5 | Experiments vary the training data and the training mutants, each at random and structurally; the only structure the mutants have is the mutation operator | Supervisor, 2026-11-17 |
| D6 | Order of work: (1) one full run on all data, (2) coarse pre-study, (3) main study | Supervisor, 2026-11-17 |
| D7 | The full run trains and scores on all data: best case for the result, worst case for the runtime. Record wall-clock time per stage | Supervisor, 2026-11-17 |
| D8 | Highway traffic waits until these results exist | Supervisor, 2026-11-17 |
| D9 | A kill counts only where the unmutated autopilot does not violate the same oracle in the same scenario | Till, 2026-11-14 |
| D10 | Draw until every scenario is drawn; read results at `NEXT_TICK_SUITE_SIZES`; 100 repetitions | Till, 2026-11-14 |
| D11 | The other six monitors (G1 to G4, I1, I2) are not used: their results are not trusted yet | Till, 2026-11-14 |
| D12 | TTC threshold 1.5 s, front and rear; 2 s and 3 s as sensitivity runs. The sweep cannot set it: the baseline never goes below 6.5 s TTC, the tick-0 value (`NOTES.md`) | Till, 2026-11-18 |
| D13 | TG threshold 0.8 s front, 0.5 s rear. Front: the baseline's violations cluster at 0.795 s and 0.808 s, so 0.8 s removes 3.7% of scenarios, while 0.85 s and above remove 5.1%. Rear: the baseline never goes below 0.64 s after its own lane change | Till, 2026-11-18 |
| D14 | Rear vehicle counts only within 20 ticks after an ego lane change (`after_lane_change`); otherwise the oracle measures the other vehicles' behaviour, not the mutant's | Till, 2026-11-18 |
| D15 | Every mutant has a G0 kill share of at most 0.001% of the scenarios | Till, 2026-11-26 |
| D16 | 10 to 20 times more scenarios; the number of mutants grows by the remaining storage factor | Till, 2026-11-26 |
| D17 | Only (scenario, mutant) outcomes are stored, not ticks | Till, 2026-11-26 |
| D18 | An unmutated vehicle layer (physical limits only) and a layered, fully mutable safety design in `Autopilot.kt` | Till, 2026-11-26 |
| D19 | New mutation operators (off by one, scale by ±x%) go into a local fork of MutantKraken | Till, 2026-11-26 |
| D20 | Speed grid: ego 80/100/120 km/h, other vehicles 70/90/110/130 km/h with one driver profile per speed, all combinations enumerated (3,515,625), positions drawn inside the cells | Till, 2026-11-26 |
| D21 | The speed grid replaces the old enumeration; the database is rebuilt from scratch and no old data are used | Till, 2026-11-26 |
| D22 | The rarity target is chased for G0 first; TTC and TG are recorded anyway and can get a target later | Till, 2026-12-03 |
| D23 | Autopilot v2 is layered (perception, planner, supervisor, unmutated actuator) with disjoint inputs for planner and supervisor; see `docs/v2-scenarios-and-mutants-plan.md` section 9 | Till, 2026-12-03 |
| D24 | Perception faults are systematic (every tick), not transient, so a kill stays a function of the starting scenario (D3, D9) | Till, 2026-12-03 |
| D25 | No greedy strategy in the draw experiments; they compare random drawing with the grouped strategies | Till, 2026-12-11 |
| D26 | Grouped-equal keeps one random class order per repetition for all rounds (not a new order per round). Same time-to-kill distribution per mutant, wider spread across repetitions; one repetition models one test campaign | Till, 2026-12-11 |
| D27 | "Dangerous distance" (supervisor's question, 2026-12-11) means the TTC and TG oracles of D1 on the existing own-lane columns, in addition to G0, which stays as it is. Their trees are scored on their own kills (D2) and also on the G0 kills: the leaves give the classes, while the pool, the D9 filter and the scoring mutants come from G0. This tests whether a dangerous-distance tree finds the rare accident mutants faster than random drawing. Target-lane values at a lane change were considered and dropped: for ordinary gaps they repeat the existing columns, and a car beside the ego is already a G0 collision (`NOTES.md`) | Till, 2026-12-11 |
| D28 | The TTC and TG thresholds are swept again on the v2 data (P5); the defaults stay those of D12 and D13, and every threshold remains a parameter | Till, 2026-12-11 |
| D29 | Two combined distance oracles (supervisor, 2026-12-14): `TTC_OR_TG` (a run violates TTC or TG) and `TTC_AND_TG` (it violates both), each with its own trees, drawn and scored like the other oracles. They are combined per (scenario, controller) from the TTC and TG exports, with those exports' thresholds; D9 applies to the combined oracle, so `TTC_OR_TG` loses every scenario where the baseline violates either and `TTC_AND_TG` only those where it violates both | Supervisor and Till, 2026-12-15 |

### Proposed, pending confirmation with the supervisor

| # | Proposal | Default to implement |
| --- | --- | --- |
| P1 | In reduced-data conditions, 30% of mutants are held out first (stratified by operator) and suites are scored on them; the reduction applies only to the training mutants' pairs | Implement; make the held-out share a parameter |
| P2 | Pre-study levels and repeats (section 5) | Implement as a config file, not hard-coded |
| P3 | Leaf bounds 16, 68, 160, 512 (68 and 160 are the TSC class counts at tick 0) | Default list, configurable |
| P4 | Oracles use only the vehicle in front and behind on the ego's lane; neighbouring lanes stay tree input | Implement |
| P5 | TTC and TG thresholds are chosen by a sweep that uses only the baseline (step A.2a): per oracle and side, the largest threshold where the baseline violates at most 5% of scenarios. Mutant data does not enter the choice (Till, 2026-11-17) | Implement; `max_pool_loss = 0.05` as a parameter |
| P6 | Front and rear thresholds are separate parameters: `ttc_front`, `ttc_rear`, `tg_front`, `tg_rear` (Till, 2026-11-17) | Implement; equal front and rear values unless the sweep picks otherwise |
| P7 | Lane-change oracle `LC` (Till, 2026-12-18), absolute per run like TTC and TG (D9 stays downstream). At every ego lane change, from the tick before it: the time gap to the target lane (`min_lc_target_tg_s`) OR the bumper clearance to the far lane beyond it (`min_lc_far_gap_m`, 0 when overlapping; the simultaneous merge of all v2 accidents, `NOTES.md`). Also recorded, not in the oracle by default: the far clearance counting only vehicles whose blinker points at the target lane (`min_lc_far_signal_gap_m`, rear mode `signalled`), the clearance to signalling cut-ins next to the ego (`min_cut_in_signal_*`) and `n_other_lane_changes`. Needs the re-evaluation | Implement; target 0.8 s, far 10 m (the supervisor corridor's smaller side in bumper clearance), rear mode `always`; all swept and configurable |

### Still open (parameters, with suggested defaults)

| # | Question | Suggested default |
| --- | --- | --- |
| O1, O2, O3 | Thresholds and rear mode | Settled as D12 to D14 after the sweep (`NOTES.md`). Keep them as config parameters |
| O4 | Mutant count: the discussion used 172, the registry has 174 | Use all mutants present in the data after cleaning (section 4, step A); log the ids |
| O5 | Extra run weighting every mutant equally (pair weight 1 / number of scenarios killing that mutant) | Implement as an option, off by default |
| O6 | Reference tree on the nine raw grid cells of `scenario_starting_configurations` | Optional, not part of the first run |

Why fixed thresholds from the literature fit poorly here (O1, O2, P5, P6): every starting scenario has the same geometry. The
grid generator places vehicles at the cell centres (50, 110 and 170 m), so the bumper gap to the front and rear cell is
about 55 m. Only the speeds differ (ego 25 m/s; calm 16.7, normal 25, speedy 33.3 m/s). At tick 0 the front TG is
therefore about 2.2 s and the TTC is 6.6 s or infinite, so no scenario starts below a plausible threshold. A rough
re-simulation of the baseline's cruise control over 4 s keeps it above about 7 s TTC and 1.7 s TG while following a car.
Even a mutant that never brakes reaches only about 1.3 s TTC, near t = 4 s and behind a calm leader. A TTC threshold
of 1.5 s therefore catches mainly lane changes, cut-ins and collisions, which is close to the accident oracle. The baseline
itself changes lanes with only 20 m free ahead and 15 m behind (TG about 0.8 s and 0.6 s at 25 m/s). Its own lane changes
can therefore break a shared TG threshold, mostly at the rear, and D9 then removes those scenarios. These numbers are an
estimate from the code, not measured; the sweep replaces them.

## 4. Pipeline to implement

Each step lists its output and an acceptance check. Write intermediate results to Parquet so later
steps do not touch the tick table again.

### A. Per-pair outcomes and kill matrices

1. Table `scenario_mutant_outcomes`, one row per (`scenario_config_id`, `mutant_id`):
   - `accident_any`: whether the ego collided with another vehicle at any tick.
   - `min_front_ttc`, `min_front_tg`, `min_rear_ttc`, `min_rear_tg` over all ticks (NULL as +infinity),
     plus the same four for the diagonal directions (front/rear left/right) kept for reference since
     no per-tick data survives to recompute them later; the oracles (P4) use only front/rear.
   - `min_rear_ttc_after_lc`, `min_rear_tg_after_lc`: the same, but only over ticks within
     `lc_window_ticks` (default 20) after a tick whose `ego_lane` differs from the previous tick.
   - `n_ticks`, `first_accident_tick`.
   - Implemented as the table `ScenarioMutantOutcomesTable`, written directly by the live evaluation
     worker's `ScenarioMutantOutcomeMetric` as each run finishes — no per-tick table backs this
     anymore. It also stores `n_lane_changes` (for A.2a), `n_runs` (always 1: a later evaluation run
     re-evaluating the same pair overwrites the row rather than merging into it) and
     `lc_window_ticks`. The earlier batch-rebuild-from-ticks path (`ScenarioMutantOutcomes.kt`,
     `./gradlew buildScenarioMutantOutcomes`) is only on the branch `tick-evaluation`.
2. Kill matrices, one per oracle, computed in Python from that table with thresholds as parameters:
   - Oracle TTC: `front_ttc < ttc_front OR rear_ttc[_after_lc] < ttc_rear` (P6); oracle TG likewise
     with `tg_front` and `tg_rear`.
   - Kill = mutant violates and baseline (`mutant_number = -1`) does not, in the same scenario (D9).
   - Scenarios where the baseline violates are **removed from that oracle**: they are neither
     training rows nor drawable test scenarios for it. Save them as a separate list with a flag
     "at least one mutant avoided the violation".
2a. Threshold sweep (P5), in Python over `scenario_mutant_outcomes`, no new table. Per oracle (TTC, TG),
   side (front, rear) and rear mode (O3), for each value in the sweep grid (O1, O2) report: the number of
   scenarios the baseline violates, how many of them follow a baseline lane change, and the remaining
   pool size. Pick the largest value with a baseline-violating share of at most `max_pool_loss`. Only the
   baseline enters this choice. As a description only (full run), also report: killable mutants, the share of
   mutants killed in more than 90% of scenarios, and the Jaccard overlap of each kill matrix with the G0
   matrix. Write the chosen values into the run config. Implemented in `ThresholdSweep.kt` (`./gradlew runThresholdSweep`)
   (outputs `sweep.csv` and `chosen.json` under `postEvaluation/threshold_sweep/`).
   Since 2026-12-11 the sweep reads the baseline rows first and then streams the mutant rows, so the
   v2 table does not have to fit into memory. The TG grid now contains 0.8 s (D13). The scenarios are
   those with a baseline row, so a partly evaluated set does not count its unevaluated scenarios as
   violation-free.
   `./gradlew exportOracleViolations --args="--oracle=ttc|tg"` writes the violating rows of one oracle,
   the baseline included, to `postEvaluation/oracle_violations/<oracle>/violations.csv` with
   `thresholds.json`. The thresholds default to D12/D13, or come from `chosen.json` with `--fromSweep=true`.
   The file has the same key columns as `accidents.csv`, so the tree learner and the draws read either.
3. Cleaning, per oracle: drop mutants that kill nowhere; group mutants with identical kill columns
   and keep one representative per group (record the groups). AiPilot is not a training or scoring
   mutant; keep its row as an outside check.

Acceptance: one outcome row per (scenario, controller) and no duplicates per pair; per oracle, a
log of valid scenarios, killable mutants, duplicate groups and baseline-violating scenarios.

### B. Tick-0 features and TSC classes

One row per starting scenario, taken from the baseline's tick-0 row (tick 0 is identical for all
controllers): `ego_lane` plus TTC and TG to the six neighbours (13 columns; NULL stays missing for
LightGBM). Add the project TSC class (`current_tsc_instance_id` at tick 0) and the static-distance TSC
class (evaluate `tscWithStaticDistances()` on the tick-0 state).

Acceptance: 196,608 rows. A re-implementation of the predicates predicts 68 distinct project-TSC
classes and 160 static-TSC classes at tick 0; check against the data and report any difference.

Status (2026-12-09): no tick-0 rows are stored any more (D17), so the features come from the start
configuration in `scenario_starting_configurations` instead (`StartScenarioFeatureExport.kt`,
`./gradlew exportStartScenarioFeatures`, written to `postEvaluation/start_scenario_trees/data/`). One row per
scenario, in four switchable groups:
- `ego`: lane, speed, lanes to the left and right.
- `relative-kinematics`: per ego-relative slot (rear, beside, front × lane offset −2 to +2): present, speed
  difference, gap.
- `relative-time-gaps`: TTC and TG for every slot, with the definitions of
  `ScenarioMutantOutcomeMetric`. A present vehicle that is not closing in gets the TTC `--ttcNotClosing`
  (default 1e4 s), so it differs from "no vehicle" (empty). Since 2026-12-18 the beside slots have them too:
  bumper clearance, 0 (TTC and TG 0) when the boxes overlap, otherwise ahead or behind by the offset's sign.
- `raw-grid` (O6): the speed of each of the nine absolute cells.

The TSC classes of this step are still open.

### C. Tree learning (new script, e.g. `scripts/decision_tree_start_scenarios.py`)

Inputs: features (B), one kill matrix (A), a condition spec (JSON: training mutants, which of their
pairs are visible, scoring mutants, seed, thresholds, leaf bound).

- **Rows.** Conceptually one row per visible (scenario, training mutant) pair, label = killed.
  Implement it collapsed: per scenario two rows with identical features, one labelled 1 with weight =
  visible killed pairs, one labelled 0 with weight = visible non-killed pairs. Keep zero-weight rows
  so every scenario has exactly two rows; drop scenarios with no visible pair. For a single
  LightGBM tree this gives the same split gains as the full pair table with about 86 times fewer
  rows (393,216 instead of 33.8 million). Verify once on a subset (e.g. 2,000 scenarios): fit on raw pairs and on collapsed rows and
  assert identical tree structure.
- **Model.** `LGBMClassifier(n_estimators=1, learning_rate=1.0, random_state=0)`, class weighting
  `balanced` applied through the row weights.
- **Search.** Optuna TPE (seed 0), 200 trials per leaf bound. Parameters: `num_leaves` 4 to bound
  (log), `max_depth` 2 to 20, minimum leaf size 20 to 5000 pairs, `min_split_gain` 0 to 1. With
  collapsed rows, `min_child_samples` counts rows, not pairs: express the minimum leaf size via
  `min_sum_hessian_in_leaf`, or search a minimum number of scenarios per leaf and set
  `min_child_samples = 2 * scenarios`. Document which.
- **Scoring a trial.** 5 inner folds over the training mutants, grouped by mutant (stratified by
  operator where possible). Fit on 4 folds, score weighted ROC-AUC (`sample_weight`) on the visible
  pairs of the fifth fold's mutants, average over folds. The scoring mutants of the condition are
  never used here.
- **Final tree.** Refit the best setting on all training data. Record best parameters, mean CV AUC,
  actual leaf count and depth, and wall-clock time of search, refit and labelling.
- **Labels.** Predict the leaf for all 196,608 scenarios (the tree is applied to every scenario,
  including those not visible in training). Store in a new table, e.g.
  `scenario_leaf_assignments(run_id, scenario_config_id, leaf_node_id)`, with run metadata in
  `scenario_tree_runs` (condition, oracle, leaf bound, thresholds, seeds, training and scoring mutant
  ids, git commit, timings). Follow the pattern of `decision_tree_runs`.

Status (2026-12-09): implemented for oracle G0 and the condition "full" in
`scripts/start_scenario_trees/learn_start_scenario_trees.py` (config `config.full.json`). Since
2026-12-11 the learner also accepts the oracles TTC and TG (`config.full.ttc.json`, `config.full.tg.json`):
`kills_file` names the `violations.csv` to learn from, and its `thresholds.json` is stored in the run's
`config_json` as `oracle_thresholds`. Since 2026-12-15 also `TTC_OR_TG` and `TTC_AND_TG` (D29; `config.full.ttc_or_tg.json`,
`config.full.ttc_and_tg.json`), whose kill files `exportOracleViolations --oracle=ttc_or_tg|ttc_and_tg` combines
from the TTC and TG exports. Inputs are the
feature export of step B and the files of `./gradlew exportMutantFailures`. Results go to
`scenario_tree_runs`, `scenario_leaf_assignments` and `scenario_tree_run_mutants` (created by
`exportStartScenarioFeatures`) and to `postEvaluation/start_scenario_trees/run_<id>/`.
- The minimum leaf size is searched in scenarios (`min_leaf_scenarios`, default 20 to 5,000), and
  `min_child_samples = 2 × min_leaf_scenarios`, because every scenario has two collapsed rows. The collapse
  check (`--verify-collapse N`) passes.
- The CV folds are grouped by kill group (identical kill columns share a fold), so
  `min(cv_folds, number of kill groups)` folds are used. With fewer than two groups, trials are scored in
  sample and the run records `cv_mode = in_sample_fallback`.
- Trials run one after another, on datasets that are binned once per fold. This replaces the
  concurrent-trial split of the old script.

### D and E. Draw experiments (lookups only, no simulation)

Pool: the valid scenarios of the oracle (baseline-violating ones removed). Every repetition draws the
whole pool in the strategy's order.

| Strategy | Order |
| --- | --- |
| Random | Uniform permutation |
| Grouped, equal | Cycle over the classes in one random class order per repetition (D26), uniform scenario within the class, without replacement |
| Grouped, weighted | Pick a class with probability proportional to its kill rate on the **training** mutants, uniform within the class, without replacement. Unlike the tick-level code, once all positive-weight classes are empty, continue with the remaining classes uniformly, so that every scenario is drawn (D10) |

Groupings: project TSC, static-distance TSC, and each tree (oracle x leaf bound).

Measures per scoring mutant and repetition:

- Time to kill = 1 + the smallest position of any scenario that kills it. Compute it as a lookup
  (position array indexed by scenario, minimum over the mutant's killing scenarios), not by drawing
  step by step.
- Suite size curve = number of scoring mutants with time to kill <= n, for n in
  `NEXT_TICK_SUITE_SIZES`.

Report median and spread over the 100 repetitions. Acceptance: for the random
strategy the mean time to kill of each mutant matches (N + 1) / (K + 1), with N valid scenarios and
K killing scenarios, within sampling error.

Outputs per run: CSV of time to kill per (strategy, repetition, mutant) and CSV of the suite-size
curves, under `postEvaluation/start_scenario_draws/run_<id>/`.

Status (2026-12-09): implemented in `postEvaluation/startScenarioDraws/` (`./gradlew runStartScenarioDraws`)
for the tree groupings; the TSC groupings wait for the TSC classes of step B.
- **Inputs.** Pool, classes, and training and scoring mutants come from `scenario_tree_runs`,
  `scenario_leaf_assignments` and `scenario_tree_run_mutants`. The kills come from `accidents.csv`, the
  file the trees were learned from. A full scan of `scenario_mutant_outcomes` is avoided, because
  `accident_any` has no index. The pool size and the killed training pairs are checked against the tree
  run.
- **Exact, without the full order.** The full draw order is never built; only the positions of the
  scenarios that kill some mutant are computed:
  - Random draws those positions as distinct uniform positions.
  - Grouped-equal draws each scenario's rank in its class, which fixes its round, and one class order
    per repetition; within a round, a scenario's offset is the number of still active classes ahead of
    its class in that order.
  - Grouped-weighted simulates the class sequence until every scoring mutant is killed.

  Unit tests compare each strategy against a literal implementation that builds the full order.
- **Grouped-weighted after the positive classes run empty.** "Continue with the remaining classes
  uniformly" is implemented as equal weight per remaining class (not per scenario).
- **Parallel and reproducible.** Every (tree run, strategy, repetition) is a task on a thread pool
  (`--threads`). Its seed depends only on (`--seed`, strategy, repetition), so results do not depend on
  the thread count, and random drawing is identical across tree runs of the same pool.
- **Outputs.** Besides the two CSVs, each run gets `suite_size_summary.csv`, `time_to_kill_summary.csv`
  (with the expectation (N + 1) / (K + 1)) and `config.json`. The acceptance check of the random strategy
  is logged as the largest |z| over the scoring mutants.
- **Cross-scoring (D27).** `--trainKillsCsv=` names the kill file the trees were learned from (the old name
  `--accidentsCsv=` still works). `--scoreKillsCsv=` scores the same trees on another oracle. The output
  then goes to `run_<id>_score_<oracle>/`. In that mode the pool is every leaf-assigned scenario the
  scoring baseline does not violate. The scoring mutants are all mutants that kill there, one per distinct
  kill set (lowest id, as `dedup_mutants` does). The weights of grouped-weighted still come from the
  tree's own oracle, restricted to that pool. Random drawing is therefore the same for every tree scored on
  that pool, and so is the set of scoring mutants. The pool-size and training-pair checks still compare
  against the tree's own pool.

## 5. Experiment conditions

| Condition | Training data | Scoring mutants | Status |
| --- | --- | --- | --- |
| Full run | All pairs of all mutants | Same mutants | Decided (D6, D7); run first |
| Fewer data, random pairs | Share p of the training mutants' pairs, drawn independently per pair | Held-out mutants | D5; held-out rule is P1 |
| Fewer data, random scenarios | Share p of the scenarios, all training mutants' pairs on them | Held-out mutants | D5; P1 |
| Fewer mutants, random | Share q of the mutants, all their scenarios | The other mutants | D5 (supervisor: the weaker condition) |
| Fewer mutants, by operator | All mutants except one operator | That operator's mutants | D5 |

Held-out split: 30%, stratified by operator, seeds 0 to n-1. Pre-study grid (P2), to adjust after the
full run's runtime is known:

| Condition | Levels | Repeats |
| --- | --- | --- |
| Random pairs | p = 50%, 10%, 1% | 3 |
| Random scenarios | p = 50%, 10%, 1% | 3 |
| Random mutants | q = 70%, 30% | 3 |
| By operator | leave out each of the 3 operators | 1 each |

Each condition runs all three oracles and all leaf bounds. Estimated cost per run with collapsed rows:
3 oracles x 4 bounds x 200 trials x 5 folds = 12,000 single-tree fits, about 80 minutes on one core
(about 0.4 s per fit, extrapolated from a synthetic benchmark, not measured on real data). The full
run replaces this estimate with measured times.

## 6. Rules for implementers

- The scoring mutants of a condition must never influence the tree, its hyperparameters or the class
  weights. The full run is the only deliberate exception.
- Do not label ticks, and do not use the six other monitors or the neighbouring-lane values in an
  oracle.
- Keep thresholds, leaf bounds, shares, seeds and the rear-vehicle mode in a config file; write the
  config and the git commit into every run's metadata.
- Log wall-clock time per stage in every run; the supervisor asked how many runs fit into 24 hours.
- Leave the old tick-level pipeline (branch `tick-evaluation`) untouched.

## 7. Later: highway traffic (not now)

Deferred until the results above exist (D8). Idea as discussed: let vehicles drive in normal
highway traffic with the unmutated autopilot as ego; classify the ticks with the trees and TSCs to get
their distribution; draw random ticks per class and use each as a new starting scenario for all
mutants (4 s); use these to learn a better tree or refine the existing one. Note that the current
highway table (`highway_traffic_scenarios`) stores lane, position, speed and TSC class per vehicle and
tick, but not the TTC and TG values the trees need; these must be recorded or recomputed.

## 8. Next iteration: rare-kill mutants and the speed grid

On the first scenario set, 12 mutants had an accident in 17 to 29% of the scenarios. That is far above the target
of D15, so the next iteration changes the scenario set, the Autopilot and the mutation operators (D15 to D21). The
plan, the size calculation and the order of work are in `docs/v2-scenarios-and-mutants-plan.md`.

Several numbers in this file were measured on the old grid and must be measured again on the new data: the 196,608
scenarios, the 55 m start gap, the 68 and 160 TSC classes at tick 0 (step B and P3), and the thresholds of D12 and
D13.
