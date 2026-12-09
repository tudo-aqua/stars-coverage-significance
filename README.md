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
python scripts/start_scenario_trees/learn_start_scenario_trees.py \
  --uri postgresql://stars:stars@ls14-sting1.cs.tu-dortmund.de:6432/stars
```

The settings are in `scripts/start_scenario_trees/config.full.json`. Override them with `--n-trials`,
`--leaf-bounds` or `--set key=value` (for example `--set feature_groups.raw-grid=true`).
`--verify-collapse 2000` first checks that the collapsed rows give the same tree as one row per pair.
Without `--uri` nothing is written to the database. Each run also writes `tree.txt`, `tree.dot`,
`leaf_stats.csv`, `mutants.csv`, `model.txt`, `config.json` and `run.log` to
`postEvaluation/start_scenario_trees/run_<id>/`.

## 8) Draw experiments

Compare random drawing, greedy drawing and drawing by tree leaf (`docs/test-bed-plan.md`, steps D and E).
It needs the tree runs of section 7 and `accidents.csv` of section 6:

```bash
./gradlew --no-daemon runStartScenarioDraws
```

Options:
- `--treeRuns=2,3` (default: every run of `scenario_tree_runs`)
- `--strategies=random,greedy,grouped_equal,grouped_weighted`
- `--repetitions` (default 100) and `--seed` (default 0)
- `--suiteSizes` (default 1 to 2000, as in the tick-level pipeline)
- `--threads` (default: all processors)
- `--outputDir` and `--accidentsCsv`

The repetitions run in parallel, and the results do not depend on the thread count. Per tree run,
`postEvaluation/start_scenario_draws/run_<id>/` holds:
- `time_to_kill.csv`
- `time_to_kill_summary.csv`, with the expectation of random drawing
- `suite_size_curves.csv` and `suite_size_summary.csv`
- `config.json`
