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

Run the evaluation (one worker process per processor, bounded by memory):

```bash
./gradlew --no-daemon runEvaluation --args="--bufferProcessors=2 --reservedMemoryMib=65536"
```

Options: `--bufferProcessors` (default 0), `--reservedMemoryMib` (default 32768), `--maxWorkerRssMib`
(default 10240), `--workerHeapMib` (default 6144), `--maxChunksPerWorker` (default 1000) and
`--staleJobMinutes` (default 30).

Watch the progress from a second tmux window (`Ctrl+b c`, then `docker exec -it stars-evaluation /bin/bash`):

```bash
./gradlew --no-daemon startProgressMonitor
```

Check the size of the database:

```bash
docker exec stars_db du -sh /var/lib/postgresql/data
```
