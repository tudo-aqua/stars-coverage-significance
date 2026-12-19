# STARS Coverage Significance

## 1) Build the images

Evaluation image (builds SUMO from source, takes several minutes):

```bash
docker build --no-cache -t stars-evaluation:latest .
```

Mutation image (only needed to regenerate the mutants; expects the `mutant-kraken` fork in `../mutant-kraken`
on branch `stars-operators`):

```bash
docker build --build-context mutant-kraken=../mutant-kraken -t mutation-base-image -f Dockerfile_Mutation .
```

## 2) Start the database and PgBouncer

```bash
docker compose -p stars up -d
docker compose -p stars ps
```

PostgreSQL listens on port 5432, PgBouncer on 6432. Stop with `docker compose -p stars down`; adding `-v`
also deletes the database volume.

## 3) Open a tmux session and enter the evaluation container

```bash
tmux new -s stars
docker run -it --name stars-evaluation stars-evaluation:latest /bin/bash
git checkout v2-speed-grid-and-literal-operators
git pull
```

Detach with `Ctrl+b d` and reattach with `tmux attach -t stars`.

## 4) Seeding

Preview the scenarios without a database:

```bash
./gradlew --no-daemon prepareDatabaseAndSeedWithScenariosAndMutants --args="--dryRun=true --egoSpeeds=100"
```

Seed the TSCs, the scenarios with an ego speed of 100 km/h, and the mutants:

```bash
./gradlew --no-daemon prepareDatabaseAndSeedWithScenariosAndMutants --args="--egoSpeeds=100"
```

Add the 80 and 120 km/h scenarios later. Keep 100 first: the seeder resumes after the stored 100 km/h block
and refuses another order.

```bash
./gradlew --no-daemon prepareDatabaseAndSeedWithScenariosAndMutants --args="--egoSpeeds=100,80,120"
```

Create the chunk jobs (stop the evaluation first). The jobs are added to the latest evaluation run, which is only
created if none exists. Its `DONE` jobs are kept and every other job is removed; the run then gets jobs for the
scenarios that no `DONE` job covers for that mutant. So after adding scenarios only the new ones, and the jobs
that did not finish, are evaluated, in the same run:

```bash
./gradlew --no-daemon createChunkJobs
```

To clear the chunk job table and evaluate everything again in a new run, for example after changing the
Autopilot or the mutants:

```bash
./gradlew --no-daemon createChunkJobs --args="--skipEvaluated=false"
```

## 5) Evaluation

Run the evaluation on every STING, inside the container of section 3, after the chunk jobs exist (section 4).

ls14-sting1 (also runs PostgreSQL and PgBouncer, so two processors and 64 GiB stay free for them):

```bash
./gradlew --no-daemon runEvaluation --args="--bufferProcessors=2 --reservedMemoryMib=65536"
```

ls14-sting2:

```bash
./gradlew --no-daemon runEvaluation
```

ls14-sting3-4:
```bash
./gradlew --no-daemon runEvaluation --args="--workerHeapMib=3072 --maxWorkerRssMib=4096"
```

Options of `runEvaluation`: `--bufferProcessors` (default 0), `--reservedMemoryMib` (default 32768),
`--maxWorkerRssMib` (default 10240), `--workerHeapMib` (default 6144), `--maxChunksPerWorker` (default 1000) and
`--staleJobMinutes` (default 30). To stop a host, press `Ctrl+c` in its tmux session; while another host is still
running, its unfinished jobs go back to the queue after `--staleJobMinutes`; otherwise the next
`createChunkJobs` removes and recreates them.

Watch the progress from a second tmux window on any host (`Ctrl+b c`, then
`docker exec -it stars-evaluation /bin/bash`):

```bash
./gradlew --no-daemon startProgressMonitor
```

Check the size of the database:

```bash
docker exec stars_db du -sh /var/lib/postgresql/data
```

## 6) Results

Download the accident (G0) outcomes once the evaluation has finished. The task runs on any machine that reaches
the database; it connects to PgBouncer on ls14-sting1 by default, and the `DB_HOST`, `DB_PORT`, `DB_NAME`,
`DB_USER` and `DB_PASSWORD` environment variables override that:

```bash
./gradlew --no-daemon exportMutantFailures
```

It keeps only the rows of `scenario_mutant_outcomes` that have an accident, plus the row count per controller,
and writes `accidents.csv`, `controllers.csv`, `scenarios.csv`, `data.json` and `data.js` to
`postEvaluation/mutant_failures/` (options: `--outputDir`, `--mutantSourceDir`, `--autopilotSource`).
`controllers.csv` also holds each mutant's operator and its change as a diff against `Autopilot.kt`
(`code_before`, `code_after`).

Open `postEvaluation/mutant_failures/index.html` in a browser; it reads `data.js` and needs no server. It shows
how many mutants fail and how often, what each mutant changed (as a diff), how many of the failing mutants fail
in each failing scenario, which mutants fail together, and the smallest test suite that makes every failing
mutant fail. A mutant counts as failing in a scenario only where the baseline has no accident in that scenario
(D9 in `docs/test-bed-plan.md`). Only `index.html` is checked in.

## 7) Decision trees on starting scenarios

The trees learn, from the start configuration, where mutants have accidents (G0; `docs/test-bed-plan.md`,
steps B and C). They need the files of section 6 (`exportMutantFailures`) and a feature table with one row
per scenario:

```bash
./gradlew --no-daemon exportStartScenarioFeatures
```

It writes `features.csv.gz` and `features.json` to `postEvaluation/start_scenario_trees/data/` (options:
`--outputDir`, `--ttcNotClosing`, `--vehicleLength`). It also creates the tables `scenario_tree_runs`,
`scenario_leaf_assignments` and `scenario_tree_run_mutants`.

Then learn one tree per leaf bound (Python 3.8 or later, `pip install -r scripts/start_scenario_trees/requirements.txt`):

```bash
python scripts/start_scenario_trees/learn_start_scenario_trees.py
```

The learner writes to the study database, like the Gradle tasks: PgBouncer on ls14-sting1, with the same
`DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER` and `DB_PASSWORD` overrides. `--uri postgresql://...` replaces the
whole connection, and `--no-db` writes only the files. It prints `Run <id> recorded` for every tree run.

The settings are in `scripts/start_scenario_trees/config.full.json`. Override them with `--n-trials`,
`--leaf-bounds` or `--set key=value` (for example `--set feature_groups.raw-grid=true`).
`--verify-collapse 2000` first checks that the collapsed rows give the same tree as one row per pair.
Each run also writes `tree.txt`, `tree.dot`, `leaf_stats.csv`, `mutants.csv`, `model.txt`, `config.json`
and `run.log` to `postEvaluation/start_scenario_trees/run_<id>/`.

## 8) Draw experiments

Compare random drawing with drawing by tree leaf (`docs/test-bed-plan.md`, steps D and E).
It needs the tree runs of section 7 and `accidents.csv` of section 6:

```bash
./gradlew --no-daemon runStartScenarioDraws
```

Options:
- `--treeRuns=2,3` (default: every run of `scenario_tree_runs`)
- `--oracle=G0|TTC|TG`: without `--treeRuns`, only the runs of this oracle. A run selected this way that was
  learned on other kill data is skipped with a warning (`WARNING: skipping run`); a run named in `--treeRuns`
  stops the call instead.
- `--strategies=random,grouped_equal,grouped_weighted`
- `--repetitions` (default 100) and `--seed` (default 0)
- `--suiteSizes` (default 1 to 2000, as in the tick-level pipeline)
- `--threads` (default: all processors)
- `--outputDir`
- `--trainKillsCsv`: the kill file the trees were learned from (default `accidents.csv`; `--accidentsCsv`
  is the old name). All tree runs of one call must come from this file, otherwise the pool check stops.
- `--scoreKillsCsv`: score the trees on another oracle (section 9)

The repetitions run in parallel, and the results do not depend on the thread count. Per tree run,
`postEvaluation/start_scenario_draws/run_<id>/` holds:
- `time_to_kill.csv`
- `time_to_kill_summary.csv`, with the expectation of random drawing
- `suite_size_curves.csv` and `suite_size_summary.csv`
- `config.json`

To view all draw folders in a browser, collect them into `data.js` (files only, no database, so it also runs
wherever the results were copied to):

```bash
./gradlew --no-daemon exportDrawReport
```

Then open `postEvaluation/start_scenario_draws/index.html`; it needs no server. It compares the trees by their
speedup over random drawing, separately for each oracle they were scored on. For one draw run, it shows the
mutants killed after n draws, the draws until each mutant is killed, and the tree with its leaves. It reads the
tree folders from `postEvaluation/start_scenario_trees/` (options: `--drawDir`, `--treeDir`). Only
`index.html` is checked in.

## 9) Dangerous distance: TTC and TG trees

In addition to the accident trees, trees are learned on dangerous distances (D1, D27 in
`docs/test-bed-plan.md`). A mutant violates the TTC oracle when its TTC to the vehicle in front, or the TTC of
the vehicle behind after an ego lane change, falls below a threshold; the TG oracle does the same for the
time gap. As for accidents, a kill counts only where the baseline stays above the threshold (D9).
Everything reads the existing `scenario_mutant_outcomes`; no new simulation is needed.

1. Choose the thresholds. Only the baseline decides: per value, the largest threshold it violates in at most
   5% of the scenarios (`--maxPoolLoss`). The results go to `postEvaluation/threshold_sweep/` (`sweep.csv`,
   `chosen.json`).

   ```bash
   ./gradlew --no-daemon runThresholdSweep
   ```

2. Export the violating (scenario, controller) rows of each oracle, the baseline included, to
   `postEvaluation/oracle_violations/<oracle>/violations.csv` with `thresholds.json`. The defaults are
   TTC 1.5 s, and TG 0.8 s front and 0.5 s rear (D12, D13). `--fromSweep=true` takes the values of step 1;
   `--front=`, `--rear=` and `--rearMode=always|after_lane_change` set them by hand.

   ```bash
   ./gradlew --no-daemon exportOracleViolations --args="--oracle=ttc"
   ./gradlew --no-daemon exportOracleViolations --args="--oracle=tg"
   ```

   Two combined oracles (D29) are built from these two files, without the database: `ttc_or_tg` counts a run
   that violates TTC or TG, `ttc_and_tg` one that violates both. They keep the thresholds of the two exports
   (listed in their `thresholds.json`), so export them again whenever `ttc` or `tg` changes. The D9 filter
   applies to the combination: `ttc_or_tg` drops every scenario where the baseline violates either oracle,
   `ttc_and_tg` only those where it violates both. Besides the measure columns of both files, the output
   has `violates_ttc` and `violates_tg` (0 or 1).

   ```bash
   ./gradlew --no-daemon exportOracleViolations --args="--oracle=ttc_or_tg"
   ./gradlew --no-daemon exportOracleViolations --args="--oracle=ttc_and_tg"
   ```

   The lane-change oracle `lc` (P7) reads the values taken at each ego lane change. A run violates it when
   the time gap to the target lane is below `--front=` (default 0.8 s), or the bumper clearance to the far
   lane beyond it is below `--rear=` (default 10 m). `--rearMode=signalled` counts only far-lane cars whose
   blinker points at the target lane (default `always`). The columns exist only in runs evaluated since
   2026-12-18.

   ```bash
   ./gradlew --no-daemon exportOracleViolations --args="--oracle=lc"
   ```

3. Learn the trees (section 7) with the configs of each oracle (`config.full.ttc.json`, `config.full.tg.json`,
   `config.full.ttc_or_tg.json`, `config.full.ttc_and_tg.json`, `config.full.lc.json`). Note the printed run ids.

   ```bash
   python scripts/start_scenario_trees/learn_start_scenario_trees.py --config scripts/start_scenario_trees/config.full.ttc.json
   python scripts/start_scenario_trees/learn_start_scenario_trees.py --config scripts/start_scenario_trees/config.full.tg.json
   python scripts/start_scenario_trees/learn_start_scenario_trees.py --config scripts/start_scenario_trees/config.full.ttc_or_tg.json
   python scripts/start_scenario_trees/learn_start_scenario_trees.py --config scripts/start_scenario_trees/config.full.ttc_and_tg.json
   ```

4. Draw (section 8), once per oracle. The first call scores the trees on their own kills and writes
   `run_<id>/`. The second one scores the same trees on the accidents and writes `run_<id>_score_g0/`: the tree
   gives the classes, while the pool, the D9 filter and the scoring mutants come from `accidents.csv`. This
   answers whether drawing by dangerous distance finds the accident mutants faster than random drawing.

   ```bash
   ./gradlew --no-daemon runStartScenarioDraws --args="--treeRuns=<tg ids> --trainKillsCsv=postEvaluation/oracle_violations/tg/violations.csv"
   ./gradlew --no-daemon runStartScenarioDraws --args="--treeRuns=<tg ids> --trainKillsCsv=postEvaluation/oracle_violations/tg/violations.csv --scoreKillsCsv=postEvaluation/mutant_failures/accidents.csv"
   ```

   Do the same for the TTC runs. All `run_<id>_score_g0/` folders then share the pool and the scoring mutants
   with the accident trees' own `run_<id>/`, so their random curves are equal and the trees compare directly
   in `suite_size_summary.csv`. Any kill file works as `--scoreKillsCsv`: with
   `postEvaluation/oracle_violations/ttc/violations.csv` the TG and accident trees are scored on TTC
   (`run_<id>_score_ttc/`), next to the TTC trees' own draws.

## 10) The whole analysis in one script

Once the evaluation has written `scenario_mutant_outcomes`, `scripts/run_analysis_pipeline.sh` runs sections 6
to 9 in order:
1. `exportMutantFailures` and `exportStartScenarioFeatures`
2. the threshold sweep, the TTC and TG exports and the two combinations
3. one learner call per oracle (G0, TTC, TG, TTC_OR_TG, TTC_AND_TG, LC)
4. the draws of every tree run of each oracle in the database, on their own kills and on each other oracle's
   kills (`run_<id>_score_<oracle>/`)
5. `exportDrawReport`, for the page of section 8

The draws cover the runs of earlier learner calls as well (`--oracle=`), so an earlier G0 run and the new one
are drawn side by side. Earlier runs whose kill data no longer matches are skipped with a warning, which the
script repeats at the end. Every call of the script learns new trees; it does not reuse earlier ones.

```bash
bash scripts/run_analysis_pipeline.sh
```

Settings, as environment variables:
- `ORACLES`: oracles to draw, default `"G0 TTC TG TTC_OR_TG TTC_AND_TG LC"`; `ORACLES=G0` runs only the accident analysis.
- `LEARN_ORACLES`: oracles to learn new trees for, default `$ORACLES`; `LEARN_ORACLES=""` only draws the
  tree runs already in the database.
- `SKIP_EXPORTS`: `true` skips the exports, the sweep and the violation exports and reuses their files.
- `FROM_SWEEP`: `true` exports with the thresholds of the sweep.
- `PYTHON`: default `python3`.
- `LEARNER_ARGS`: extra learner arguments, e.g. `"--n-trials 20 --leaf-bounds 16,68"` for a quick run.
- `DRAW_ARGS`: extra draw arguments, e.g. `"--repetitions=20"`.
- `SCORE_ORACLES`: oracles every tree is also scored on, default `$ORACLES`; `SCORE_ORACLES=G0` scores only on
  the accidents.

Each step's output is also written to `postEvaluation/pipeline_logs/<time>/`; the step times and all warnings
are printed at the end. An oracle that no mutant violates is skipped with a warning (the learner exits with 3
and learns nothing; its draws find no tree run). Any other failing step stops the script. To resume after
that, skip what has finished, e.g. after a failed TG learner:

```bash
SKIP_EXPORTS=true LEARN_ORACLES=TG bash scripts/run_analysis_pipeline.sh
```

## 11) Inspect one scenario × mutant run

Re-simulates one run exactly like the evaluation worker (reads the database, writes nothing to it):

```bash
./gradlew --no-daemon runManualReplay --args="--scenarioId=3129 --mutantNumber=1"   # or --mutantId=<mutants.id>
```

It writes two files to `sumoData/fcdReplay/` (option: `--outputDir`):
- `scenario_<id>_mutant_<number>.fcd.xml`: replay it in `sumo-gui` from inside `sumoData/fcdReplay` with
  `python fcdReplay.py -k fcdReplay.sumocfg -f scenario_<id>_mutant_<number>.fcd.xml`.
- `scenario_<id>_mutant_<number>.values.txt`: one row per tick with ego lane, speed, lane-change window,
  accident and every TTC/TG value behind the `min_*` columns of `scenario_mutant_outcomes` (`rear_ttc` lists the
  values of `min_rear_ttc`). The last row holds the minima, which match the stored row.
