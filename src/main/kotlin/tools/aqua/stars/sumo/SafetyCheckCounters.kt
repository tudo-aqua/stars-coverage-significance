/*
 * Copyright 2026 The STARS Coverage Significance Authors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package tools.aqua.stars.sumo

/**
 * The two checks that cover each hazard of `docs/v2-scenarios-and-mutants-plan.md` section 9.1, one
 * in the planner and one in the supervisor.
 *
 * H6 has no entry: it is an invariant of [VehicleActuator], not a decision taken twice.
 */
enum class SafetyCheck {
  /** H1, planner: the follow law on gap error and relative speed. */
  H1_PLANNER_FOLLOW,

  /** H1, supervisor: the worst-case braking-distance speed ceiling. */
  H1_SUPERVISOR_CEILING,

  /** H2, planner: the target lane's blocking-neighbour query. */
  H2_PLANNER_TARGET_LANE,

  /** H2 and H3, supervisor: the geometric corridor scan over the chosen side. */
  H2_H3_SUPERVISOR_CORRIDOR,

  /** H3, planner: room kept for a second vehicle entering the same lane. */
  H3_PLANNER_MERGE_MARGIN,

  /** H4, planner: the required rear time gap on the target lane. */
  H4_PLANNER_REAR_GAP,

  /** H4, supervisor: the deceleration the rear vehicle on the target lane would need. */
  H4_SUPERVISOR_REAR_DECELERATION,

  /** H5, planner: the commanded deceleration stays within the comfort bound. */
  H5_PLANNER_COMFORT_DECELERATION,

  /** H5, supervisor: the brake floor that keeps the follower out of hard braking. */
  H5_SUPERVISOR_BRAKE_FLOOR,
}

/**
 * Counts, per [SafetyCheck], how often it was evaluated and how often it actually constrained the
 * decision.
 *
 * Exists for the acceptance of roadmap item 5 (`docs/v2-scenarios-and-mutants-plan.md` section
 * 9.6): "every hazard is covered by two independent checks" is only true if both of a hazard's
 * checks are reached in practice. A check that never fires over a 20,000-scenario sample is not
 * redundancy, and that hazard needs a different second check.
 *
 * Not mutated (listed in `mutantkraken.config.json`'s `ignore_files`): a mutated counter would
 * produce mutants that change measurement rather than driving. One instance belongs to one
 * controller instance, and a controller instance runs one scenario, so the counts are per run.
 */
class SafetyCheckCounters {

  private val evaluations = LongArray(SafetyCheck.entries.size)
  private val constraints = LongArray(SafetyCheck.entries.size)

  /**
   * Records one evaluation of [check].
   *
   * @param check The check that ran.
   * @param constrained Whether it changed the outcome this tick, i.e. vetoed a lane change or
   *   lowered or raised the commanded speed.
   */
  fun record(check: SafetyCheck, constrained: Boolean) {
    evaluations[check.ordinal]++
    if (constrained) constraints[check.ordinal]++
  }

  /**
   * How often [check] was evaluated.
   *
   * @param check The check to report.
   * @return Number of evaluations.
   */
  fun evaluations(check: SafetyCheck): Long = evaluations[check.ordinal]

  /**
   * How often [check] constrained the decision.
   *
   * @param check The check to report.
   * @return Number of evaluations in which the check changed the outcome.
   */
  fun constraints(check: SafetyCheck): Long = constraints[check.ordinal]

  /**
   * All counts, for aggregating over a sample of runs.
   *
   * @return Per check, the number of evaluations and the number of times it constrained.
   */
  fun snapshot(): Map<SafetyCheck, Pair<Long, Long>> =
      SafetyCheck.entries.associateWith { evaluations(it) to constraints(it) }

  override fun toString(): String =
      snapshot()
          .map { (check, counts) -> "$check: ${counts.second}/${counts.first}" }
          .joinToString(", ")
}
