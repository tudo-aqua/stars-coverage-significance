#!/usr/bin/env bash
# Runs the whole analysis after the evaluation has written scenario_mutant_outcomes
# (README sections 6 to 9, docs/test-bed-plan.md steps A to E):
#
#   1. exportMutantFailures         accidents.csv, controllers.csv           (G0)
#   2. exportStartScenarioFeatures  features of every starting scenario
#   3. runThresholdSweep            TTC and TG thresholds from the baseline  (step A.2a, D28)
#   4. exportOracleViolations       violations.csv per oracle                (TTC, TG)
#   5. tree learner                 one tree run per oracle and leaf bound   (step C)
#   6. runStartScenarioDraws        every tree run of each oracle in the database (earlier ones
#                                   too), on its own kills, then on the accidents (D27)
#                                                                            (steps D and E)
#
# Run it from anywhere; it works in the repository root. The database is the study database
# (PgBouncer on ls14-sting1), as in every tool; DB_HOST, DB_PORT, DB_NAME, DB_USER and DB_PASSWORD
# override it.
#
# Settings (environment variables):
#   ORACLES       Oracles to learn and draw, default "G0 TTC TG".
#   FROM_SWEEP    "true" exports TTC and TG with the thresholds of step 3 (chosen.json) instead of
#                 the defaults of D12/D13 (TTC 1.5 s; TG 0.8 s front, 0.5 s rear). Default "false".
#   PYTHON        Python interpreter with scripts/start_scenario_trees/requirements.txt installed,
#                 default "python3".
#   LEARNER_ARGS  Extra arguments for every learner call, e.g. "--n-trials 20 --leaf-bounds 16,68".
#   DRAW_ARGS     Extra arguments for every draw call, e.g. "--repetitions=20".
#
# Every step's output goes to postEvaluation/pipeline_logs/<time>/ as well; the step times are
# printed at the end.
set -euo pipefail

cd "$(dirname "$0")/.."

ORACLES="${ORACLES:-G0 TTC TG}"
FROM_SWEEP="${FROM_SWEEP:-false}"
PYTHON="${PYTHON:-python3}"
LEARNER_ARGS="${LEARNER_ARGS:-}"
DRAW_ARGS="${DRAW_ARGS:-}"

LOG_DIR="postEvaluation/pipeline_logs/$(date +%Y%m%d_%H%M%S)"
mkdir -p "$LOG_DIR"
ACCIDENTS="postEvaluation/mutant_failures/accidents.csv"
TIMES=()

# step <name> <command...>: runs the command, tees its output to $LOG_DIR/<name>.log, records the time.
step() {
  local name="$1"
  shift
  echo
  echo "=== $name: $* ==="
  local start=$SECONDS
  "$@" 2>&1 | tee "$LOG_DIR/$name.log"
  TIMES+=("$(printf '%-32s %6d s' "$name" $((SECONDS - start)))")
}

gradle() {
  ./gradlew --no-daemon "$@"
}

# Kill file of an oracle: accidents.csv for G0, the exported violations.csv otherwise.
kills_file() {
  if [[ "$1" == "G0" ]]; then
    echo "$ACCIDENTS"
  else
    echo "postEvaluation/oracle_violations/${1,,}/violations.csv"
  fi
}

# Learner config of an oracle.
learner_config() {
  if [[ "$1" == "G0" ]]; then
    echo "scripts/start_scenario_trees/config.full.json"
  else
    echo "scripts/start_scenario_trees/config.full.${1,,}.json"
  fi
}

echo "Oracles: $ORACLES; thresholds from the sweep: $FROM_SWEEP; logs: $LOG_DIR"

# 1 and 2: the inputs of the trees.
step export_mutant_failures gradle exportMutantFailures
step export_start_scenario_features gradle exportStartScenarioFeatures

# 3 and 4: TTC and TG thresholds and their violations.
if [[ " $ORACLES " == *" TTC "* || " $ORACLES " == *" TG "* ]]; then
  step threshold_sweep gradle runThresholdSweep
  for oracle in $ORACLES; do
    [[ "$oracle" == "G0" ]] && continue
    step "export_violations_${oracle,,}" \
      gradle exportOracleViolations --args="--oracle=${oracle,,} --fromSweep=$FROM_SWEEP"
  done
fi

# 5: one learner call per oracle; it prints "Run <id> recorded" for every tree run it writes.
declare -A RUNS
for oracle in $ORACLES; do
  # shellcheck disable=SC2086 # LEARNER_ARGS is a list of arguments
  step "learn_${oracle,,}" "$PYTHON" scripts/start_scenario_trees/learn_start_scenario_trees.py \
    --config "$(learner_config "$oracle")" $LEARNER_ARGS
  RUNS[$oracle]="$(sed -n 's/^Run \([0-9][0-9]*\) recorded.*/\1/p' "$LOG_DIR/learn_${oracle,,}.log" |
    paste -sd, -)"
  if [[ -z "${RUNS[$oracle]}" ]]; then
    echo "No tree run of $oracle was recorded; see $LOG_DIR/learn_${oracle,,}.log" >&2
    exit 1
  fi
  echo "$oracle tree runs: ${RUNS[$oracle]}"
done

# 6: draws of every tree run of each oracle in the database, the runs of earlier learner calls
# included, so old and new runs can be compared. First on the tree's own kills (run_<id>/), then
# on the accidents (run_<id>_score_g0/). One call per oracle, since a call takes one training
# file. A run learned on other kill data (e.g. before the evaluation added rows) fails the pool
# check and is skipped with a warning; see the draw logs.
for oracle in $ORACLES; do
  common="--oracle=$oracle --trainKillsCsv=$(kills_file "$oracle") $DRAW_ARGS"
  step "draws_${oracle,,}" gradle runStartScenarioDraws --args="$common"
  step "draws_${oracle,,}_score_g0" \
    gradle runStartScenarioDraws --args="$common --scoreKillsCsv=$ACCIDENTS"
done

echo
echo "=== Done ==="
for oracle in $ORACLES; do
  echo "$oracle tree runs learned now: ${RUNS[$oracle]}"
  skipped="$(grep -h "^WARNING: skipping run" "$LOG_DIR/draws_${oracle,,}.log" || true)"
  [[ -n "$skipped" ]] && echo "$skipped"
done
echo "Step times:"
printf '  %s\n' "${TIMES[@]}"
echo "Results: postEvaluation/start_scenario_draws/run_<id>/ and run_<id>_score_g0/; logs: $LOG_DIR"
