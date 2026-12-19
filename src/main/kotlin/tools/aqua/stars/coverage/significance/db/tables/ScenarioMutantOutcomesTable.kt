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

package tools.aqua.stars.coverage.significance.db.tables

import org.jetbrains.exposed.sql.Table

/**
 * One row per (starting scenario, controller): the run's accident flag and the smallest TTC and TG
 * to the surrounding vehicles, written directly by
 * [tools.aqua.stars.coverage.significance.metrics.ScenarioMutantOutcomeMetric] as each evaluation
 * run finishes (no per-tick table backs this anymore).
 *
 * A `null` in one of the `min*` columns means the value was never finite during the run, i.e.
 * +infinity: it never falls below any threshold.
 *
 * The oracles (`docs/test-bed-plan.md` item P4) use only the front/rear columns; the diagonal
 * columns exist so that information isn't lost now that no per-tick data is kept.
 *
 * @property scenarioConfigId Id in [ScenarioStartingConfigurationTable].
 * @property mutantId Id in [MutantsTable] (the baseline has `mutant_number = -1`).
 * @property accidentAny Whether the ego collided with another vehicle at any tick.
 * @property firstAccidentTick First tick at which the ego collided, or `null`.
 * @property minFrontTtc Smallest TTC to the vehicle in front on the ego's lane (s).
 * @property minFrontTg Smallest time gap to the vehicle in front on the ego's lane (s).
 * @property minRearTtc Smallest TTC of the vehicle behind on the ego's lane (s).
 * @property minRearTg Smallest time gap of the vehicle behind on the ego's lane (s).
 * @property minRearTtcAfterLc Like [minRearTtc], over ticks within [lcWindowTicks] after an ego
 *   lane change only.
 * @property minRearTgAfterLc Like [minRearTg], over ticks within [lcWindowTicks] after an ego lane
 *   change only.
 * @property minFrontLeftTtc Smallest TTC to the vehicle in front on the lane left of the ego (s).
 * @property minFrontLeftTg Smallest time gap to the vehicle in front on the lane left of the ego
 *   (s).
 * @property minFrontRightTtc Smallest TTC to the vehicle in front on the lane right of the ego (s).
 * @property minFrontRightTg Smallest time gap to the vehicle in front on the lane right of the ego
 *   (s).
 * @property minRearLeftTtc Smallest TTC of the vehicle behind on the lane left of the ego (s).
 * @property minRearLeftTg Smallest time gap of the vehicle behind on the lane left of the ego (s).
 * @property minRearRightTtc Smallest TTC of the vehicle behind on the lane right of the ego (s).
 * @property minRearRightTg Smallest time gap of the vehicle behind on the lane right of the ego
 *   (s).
 * @property minLcTargetGap Smallest bumper clearance (m, 0 when overlapping) at an ego lane change
 *   to a vehicle on the target lane, in the tick before the change; `null` without an ego lane
 *   change or without such a vehicle. See
 *   [tools.aqua.stars.coverage.significance.metrics.LaneChangeClearance].
 * @property minLcTargetTg Like [minLcTargetGap], as a time gap (s).
 * @property minLcFarGap Like [minLcTargetGap], to a vehicle on the far lane, the lane beyond the
 *   target lane (simultaneous merge, hazard H3).
 * @property minLcFarTg Like [minLcFarGap], as a time gap (s).
 * @property minLcFarSignalGap Like [minLcFarGap], only vehicles whose blinker points toward the
 *   target lane.
 * @property minCutInSignalGap Smallest bumper clearance (m) over all ticks to a vehicle on a lane
 *   next to the ego whose blinker points toward the ego's lane.
 * @property minCutInSignalTg Like [minCutInSignalGap], as a time gap (s).
 * @property nLaneChanges Number of ticks at which `ego_lane` differs from the previous tick.
 * @property nOtherLaneChanges Lane changes of the other vehicles that end within one lane of the
 *   ego.
 * @property nTicks Number of ticks of the run.
 * @property nRuns Always 1: one evaluation run writes exactly one row per (scenario, mutant). A
 *   second evaluation run re-evaluating the same pair overwrites this row rather than merging into
 *   it.
 * @property lcWindowTicks Lane-change window (in ticks, not milliseconds) used for the `*AfterLc`
 *   columns.
 */
object ScenarioMutantOutcomesTable : Table("scenario_mutant_outcomes") {
  val scenarioConfigId = integer("scenario_config_id")
  val mutantId = integer("mutant_id")
  val accidentAny = bool("accident_any")
  val firstAccidentTick = long("first_accident_tick").nullable()
  val minFrontTtc = float("min_front_ttc").nullable()
  val minFrontTg = float("min_front_tg").nullable()
  val minRearTtc = float("min_rear_ttc").nullable()
  val minRearTg = float("min_rear_tg").nullable()
  val minRearTtcAfterLc = float("min_rear_ttc_after_lc").nullable()
  val minRearTgAfterLc = float("min_rear_tg_after_lc").nullable()
  val minFrontLeftTtc = float("min_front_left_ttc").nullable()
  val minFrontLeftTg = float("min_front_left_tg").nullable()
  val minFrontRightTtc = float("min_front_right_ttc").nullable()
  val minFrontRightTg = float("min_front_right_tg").nullable()
  val minRearLeftTtc = float("min_rear_left_ttc").nullable()
  val minRearLeftTg = float("min_rear_left_tg").nullable()
  val minRearRightTtc = float("min_rear_right_ttc").nullable()
  val minRearRightTg = float("min_rear_right_tg").nullable()
  val minLcTargetGap = float("min_lc_target_gap_m").nullable()
  val minLcTargetTg = float("min_lc_target_tg_s").nullable()
  val minLcFarGap = float("min_lc_far_gap_m").nullable()
  val minLcFarTg = float("min_lc_far_tg_s").nullable()
  val minLcFarSignalGap = float("min_lc_far_signal_gap_m").nullable()
  val minCutInSignalGap = float("min_cut_in_signal_gap_m").nullable()
  val minCutInSignalTg = float("min_cut_in_signal_tg_s").nullable()
  val nLaneChanges = long("n_lane_changes")
  // Default so that createMissingTablesAndColumns can add it to a table that already has rows.
  val nOtherLaneChanges = long("n_other_lane_changes").default(0L)
  val nTicks = long("n_ticks")
  val nRuns = long("n_runs")
  val lcWindowTicks = integer("lc_window_ticks")

  init {
    // Same name as the index the earlier SQL script created, so an existing table is reused as is.
    uniqueIndex("scenario_mutant_outcomes_pk", scenarioConfigId, mutantId)
  }
}
