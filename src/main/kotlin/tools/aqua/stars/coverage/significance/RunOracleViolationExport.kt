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

package tools.aqua.stars.coverage.significance

import java.io.File
import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.postEvaluation.CombinedOracleExport
import tools.aqua.stars.coverage.significance.postEvaluation.OracleCombination
import tools.aqua.stars.coverage.significance.postEvaluation.OracleThresholds
import tools.aqua.stars.coverage.significance.postEvaluation.OracleViolationExport
import tools.aqua.stars.coverage.significance.postEvaluation.ThresholdSweep
import tools.aqua.stars.coverage.significance.utils.CliArgs

/**
 * Exports the (scenario, controller) rows that violate the TTC, TG or LC (lane change) oracle, or a
 * combination of TTC and TG, for the decision trees and the draw experiments.
 *
 * The database connection comes from the usual `DB_HOST`, `DB_PORT`, ... environment variables. A
 * combination (`ttc_or_tg`, `ttc_and_tg`) reads only the two exports of its components
 * ([CombinedOracleExport]) and takes no threshold arguments.
 *
 * @param args
 * - `--oracle=ttc|tg|lc|ttc_or_tg|ttc_and_tg` (required).
 * - `--rearMode=always|after_lane_change` (default `after_lane_change`, D14); for `lc`
 *   `--rearMode=always|signalled` (default `always`: every far-lane vehicle, not only signalling
 *   ones).
 * - `--fromSweep=true` takes the thresholds of the combined choice in
 *   `postEvaluation/threshold_sweep/chosen.json`; otherwise `--front=` and `--rear=` (defaults
 *   D12/D13: TTC 1.5/1.5 s, TG 0.8/0.5 s; LC 0.8 s to the target lane and 10 m to the far lane).
 * - `--outputDir=<dir>` (default [OracleViolationExport.DEFAULT_OUTPUT_DIR]).
 */
fun main(args: Array<String>) {
  val oracle = CliArgs.requireString(args, "oracle").lowercase()
  val outputDir =
      CliArgs.optionalString(args, "outputDir") ?: OracleViolationExport.DEFAULT_OUTPUT_DIR
  OracleCombination.parse(oracle)?.let {
    CombinedOracleExport.run(it, outputDir)
    return
  }
  val rearMode =
      CliArgs.optionalString(args, "rearMode") ?: OracleViolationExport.defaultRearMode(oracle)
  val thresholds =
      if (CliArgs.optionalBoolean(args, "fromSweep", false)) {
        OracleViolationExport.fromSweep(
            File(ThresholdSweep.OUTPUT_DIR, "chosen.json"), oracle, rearMode)
      } else {
        val (defaultFront, defaultRear) =
            OracleViolationExport.DEFAULT_THRESHOLDS[oracle]
                ?: error("--oracle must be one of ${OracleViolationExport.DEFAULT_THRESHOLDS.keys}")
        val front = CliArgs.optionalDouble(args, "front")?.toFloat()
        val rear = CliArgs.optionalDouble(args, "rear")?.toFloat()
        OracleThresholds(
            oracle = oracle,
            front = front ?: defaultFront,
            rear = rear ?: defaultRear,
            rearMode = rearMode,
            source = if (front == null && rear == null) "default" else "arguments")
      }
  DbBootstrap.connect()
  OracleViolationExport.run(thresholds, outputDir)
}
