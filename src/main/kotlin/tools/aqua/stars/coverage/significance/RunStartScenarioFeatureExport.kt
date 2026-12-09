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

import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.postEvaluation.StartScenarioFeatureExport
import tools.aqua.stars.coverage.significance.utils.CliArgs

/**
 * Writes one feature row per starting scenario for the decision trees (`docs/test-bed-plan.md`,
 * step C) and creates the tables the tree script writes its results to (`scenario_tree_runs`,
 * `scenario_leaf_assignments`, `scenario_tree_run_mutants`).
 *
 * The database connection comes from the usual `DB_HOST`, `DB_PORT`, ... environment variables.
 *
 * @param args `--outputDir=<dir>` (default [StartScenarioFeatureExport.DEFAULT_OUTPUT_DIR]),
 *   `--ttcNotClosing=<seconds>` (default
 *   [StartScenarioFeatureExport.DEFAULT_TTC_NOT_CLOSING_SECONDS]) and `--vehicleLength=<meters>`
 *   (default: the scenario generator's vehicle length).
 */
fun main(args: Array<String>) {
  DbBootstrap.connectAndCreateSchema()
  val outputDir =
      CliArgs.optionalString(args, "outputDir") ?: StartScenarioFeatureExport.DEFAULT_OUTPUT_DIR
  val ttcNotClosing =
      CliArgs.optionalDouble(args, "ttcNotClosing")
          ?: StartScenarioFeatureExport.DEFAULT_TTC_NOT_CLOSING_SECONDS
  val vehicleLength = CliArgs.optionalDouble(args, "vehicleLength")
  if (vehicleLength == null) {
    StartScenarioFeatureExport.run(outputDir = outputDir, ttcNotClosingSeconds = ttcNotClosing)
  } else {
    StartScenarioFeatureExport.run(
        outputDir = outputDir,
        ttcNotClosingSeconds = ttcNotClosing,
        vehicleLengthMeters = vehicleLength)
  }
}
