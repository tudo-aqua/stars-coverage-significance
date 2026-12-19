#!/usr/bin/env bash
# Runs the whole analysis after the evaluation has written scenario_mutant_outcomes
# (README sections 6 to 10, docs/test-bed-plan.md steps A to E):
#
#   1. exportMutantFailures         accidents.csv, controllers.csv           (G0)
#   2. exportStartScenarioFeatures  features of every starting scenario
#   3. runThresholdSweep            TTC, TG and LC thresholds from the baseline (step A.2a, D28)
#   4. exportOracleViolations       violations.csv per oracle                (TTC, TG, LC), then
#                                   their combinations from those two files  (TTC_OR_TG,
#                                                                             TTC_AND_TG)
#   5. tree learner                 one call per oracle, one tree run per leaf bound (step C)
#   6. runStartScenarioDraws        every tree run of each oracle in the database (earlier ones
#                                   too), on its own kills, then on every other oracle's kills
#                                   (D27: the accidents; also the distance oracles)
#                                                                            (steps D and E)
#   7. exportDrawReport             data.js for postEvaluation/start_scenario_draws/index.html
#
# An oracle that no mutant violates (the learner exits with 3) is skipped with a warning; every
# other failing step stops the script.
#
# Run it from anywhere; it works in the repository root. The database is the study database
# (PgBouncer on ls14-sting1), as in every tool; DB_HOST, DB_PORT, DB_NAME, DB_USER and DB_PASSWORD
# override it.
#
# Settings (environment variables):
#   ORACLES        Oracles to draw, default "G0 TTC TG TTC_OR_TG TTC_AND_TG LC". TTC_OR_TG counts a
#                  run that violates TTC or TG, TTC_AND_TG one that violates both. LC is the
#                  lane-change oracle: target-lane time gap or far-lane clearance at an ego lane
#                  change.
#   LEARN_ORACLES  Oracles to learn new trees for, default $ORACLES. "" learns nothing and only
#                  draws the tree runs already in the database.
#   SKIP_EXPORTS   "true" skips steps 1 to 4 and reuses their files, e.g. to resume after a
#                  failed learner or draw step. Default "false".
#   FROM_SWEEP     "true" exports TTC, TG and LC with the thresholds of step 3 (chosen.json) instead
#                  of the defaults (D12/D13: TTC 1.5 s; TG 0.8 s front, 0.5 s rear; LC 0.8 s to the
#                  target lane, 10 m to the far lane). Default "false".
#   PYTHON         Python interpreter with scripts/start_scenario_trees/requirements.txt installed,
#                  default "python3".
#   LEARNER_ARGS   Extra arguments for every learner call, e.g. "--n-trials 20 --leaf-bounds 16,68".
#   DRAW_ARGS      Extra arguments for every draw call, e.g. "--repetitions=20".
#   SCORE_ORACLES  Oracles every tree is also scored on, besides its own, default $ORACLES.
#                  "G0" scores only on the accidents; "" scores each tree on its own kills only.
#
# Every step's output goes to postEvaluation/pipeline_logs/<time>/ as well; the step times and all
# warnings are printed at the end.
set -euo pipefail

cd "$(dirname "$0")/.."

ORACLES="${ORACLES:-G0 TTC TG TTC_OR_TG TTC_AND_TG LC}"
LEARN_ORACLES="${LEARN_ORACLES-$ORACLES}"
SKIP_EXPORTS="${SKIP_EXPORTS:-false}"
FROM_SWEEP="${FROM_SWEEP:-false}"
PYTHON="${PYTHON:-python3}"
LEARNER_ARGS="${LEARNER_ARGS:-}"
DRAW_ARGS="${DRAW_ARGS:-}"
SCORE_ORACLES="${SCORE_ORACLES-$ORACLES}"

# Exit code of the learner when no training mutant has a kill (EXIT_NOTHING_TO_LEARN there).
NOTHING_TO_LEARN=3

LOG_DIR="postEvaluation/pipeline_logs/$(date +%Y%m%d_%H%M%S)"
mkdir -p "$LOG_DIR"
ACCIDENTS="postEvaluation/mutant_failures/accidents.csv"
TIMES=()
WARNINGS=()

# step <name> <command...>: runs the command, tees its output to $LOG_DIR/<name>.log, records the
# time and returns the command's exit code (a failure stops the script unless the caller checks).
step() {
  local name="$1"
  shift
  echo
  echo "=== $name: $* ==="
  local start=$SECONDS status=0
  "$@" 2>&1 | tee "$LOG_DIR/$name.log" || status=$?
  TIMES+=("$(printf '%-32s %6d s' "$name" $((SECONDS - start)))")
  return $status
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

# Collects the warning lines of a step log ("WARNING: ...").
collect_warnings() {
  local line
  while IFS= read -r line; do
    WARNINGS+=("$1: $line")
  done < <(grep -h "^WARNING:" "$LOG_DIR/$1.log" || true)
}

echo "Draw: $ORACLES; learn: ${LEARN_ORACLES:-nothing}; skip exports: $SKIP_EXPORTS;" \
  "thresholds from the sweep: $FROM_SWEEP; logs: $LOG_DIR"

if [[ "$SKIP_EXPORTS" != "true" ]]; then
  # 1 and 2: the inputs of the trees.
  step export_mutant_failures gradle exportMutantFailures
  step export_start_scenario_features gradle exportStartScenarioFeatures

  # 3 and 4: TTC, TG and LC thresholds and their violations (TTC and TG are needed by every
  # distance oracle), then the combinations used, from the TTC and TG files.
  used=" ${ORACLES^^} ${LEARN_ORACLES^^} ${SCORE_ORACLES^^} "
  if [[ "$used" =~ \ (TTC|TG|TTC_OR_TG|TTC_AND_TG|LC)\  ]]; then
    step threshold_sweep gradle runThresholdSweep
    for oracle in ttc tg; do
      step "export_violations_$oracle" \
        gradle exportOracleViolations --args="--oracle=$oracle --fromSweep=$FROM_SWEEP"
    done
    if [[ "$used" == *" LC "* ]]; then
      step export_violations_lc \
        gradle exportOracleViolations --args="--oracle=lc --fromSweep=$FROM_SWEEP"
    fi
    for oracle in TTC_OR_TG TTC_AND_TG; do
      [[ "$used" == *" $oracle "* ]] || continue
      step "export_violations_${oracle,,}" \
        gradle exportOracleViolations --args="--oracle=${oracle,,}"
    done
  fi
fi

# 5: one learner call per oracle; it prints "Run <id> recorded" for every tree run it writes.
declare -A RUNS
for oracle in $LEARN_ORACLES; do
  status=0
  # shellcheck disable=SC2086 # LEARNER_ARGS is a list of arguments
  step "learn_${oracle,,}" "$PYTHON" scripts/start_scenario_trees/learn_start_scenario_trees.py \
    --config "$(learner_config "$oracle")" $LEARNER_ARGS || status=$?
  if [[ $status -eq $NOTHING_TO_LEARN ]]; then
    WARNINGS+=("learn_${oracle,,}: WARNING: no mutant violates $oracle; no tree learned")
    RUNS[$oracle]="none"
    continue
  elif [[ $status -ne 0 ]]; then
    echo "The $oracle learner failed (exit $status); see $LOG_DIR/learn_${oracle,,}.log" >&2
    exit $status
  fi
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
# on the kills of every other oracle in $SCORE_ORACLES (run_<id>_score_<oracle>/). One call per
# pair, since a call takes one training and one scoring file. A run learned on other kill data (e.g. before the evaluation added rows) is skipped with a
# warning, and so is an oracle without any tree run.
for oracle in $ORACLES; do
  common="--oracle=$oracle --trainKillsCsv=$(kills_file "$oracle") $DRAW_ARGS"
  step "draws_${oracle,,}" gradle runStartScenarioDraws --args="$common"
  collect_warnings "draws_${oracle,,}"
  for score in $SCORE_ORACLES; do
    # Scored on its own kills already.
    [[ "${score^^}" == "${oracle^^}" ]] && continue
    step "draws_${oracle,,}_score_${score,,}" \
      gradle runStartScenarioDraws --args="$common --scoreKillsCsv=$(kills_file "${score^^}")"
    collect_warnings "draws_${oracle,,}_score_${score,,}"
  done
done

# 7: the static page over every draw folder.
step draw_report gradle exportDrawReport
collect_warnings draw_report

echo
echo "=== Done ==="
for oracle in $LEARN_ORACLES; do
  echo "$oracle tree runs learned now: ${RUNS[$oracle]}"
done
echo "Step times:"
printf '  %s\n' "${TIMES[@]}"
if [[ ${#WARNINGS[@]} -gt 0 ]]; then
  echo "Warnings:"
  printf '  %s\n' "${WARNINGS[@]}"
fi
echo "Results: postEvaluation/start_scenario_draws/index.html (run_<id>/, run_<id>_score_<oracle>/); logs: $LOG_DIR"
