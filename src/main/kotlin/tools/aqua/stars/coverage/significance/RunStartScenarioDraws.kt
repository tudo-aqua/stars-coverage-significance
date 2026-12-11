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
import tools.aqua.stars.coverage.significance.postEvaluation.startScenarioDraws.DrawSettings
import tools.aqua.stars.coverage.significance.postEvaluation.startScenarioDraws.DrawStrategy
import tools.aqua.stars.coverage.significance.postEvaluation.startScenarioDraws.StartScenarioDrawExperiment
import tools.aqua.stars.coverage.significance.utils.CliArgs

/**
 * Draw experiments on the learned trees (`docs/test-bed-plan.md`, steps D and E).
 *
 * The database connection comes from the usual `DB_HOST`, `DB_PORT`, ... environment variables.
 *
 * @param args `--treeRuns=<id,id,...>` (default: all runs of `scenario_tree_runs`),
 *   `--oracle=<G0|TTC|TG>` (without `--treeRuns`: only the runs of this oracle; runs that do not
 *   match the kill data are then skipped with a warning),
 *   `--strategies=<random,grouped_equal,grouped_weighted>` (default: all), `--repetitions=<n>`
 *   (default 100), `--seed=<n>` (default 0), `--suiteSizes=<n,n,...>` (default the suite sizes of
 *   the tick-level pipeline), `--threads=<n>` (default: all processors), `--outputDir=<dir>`,
 *   `--trainKillsCsv=<file>` (the kill data the trees were learned from; `--accidentsCsv=` is an
 *   older name for it) and `--scoreKillsCsv=<file>` (score on another oracle, D27; default: the
 *   training kills).
 */
fun main(args: Array<String>) {
  DbBootstrap.connect()
  val defaults = DrawSettings()
  StartScenarioDrawExperiment.run(
      DrawSettings(
          treeRunIds = CliArgs.optionalIntList(args, "treeRuns"),
          oracle = CliArgs.optionalString(args, "oracle")?.uppercase(),
          strategies =
              CliArgs.optionalString(args, "strategies")?.split(",")?.map {
                DrawStrategy.byLabel(it.trim())
              } ?: defaults.strategies,
          repetitions = CliArgs.optionalInt(args, "repetitions") ?: defaults.repetitions,
          seed = CliArgs.optionalString(args, "seed")?.toLong() ?: defaults.seed,
          suiteSizes = CliArgs.optionalIntList(args, "suiteSizes") ?: defaults.suiteSizes,
          threads = CliArgs.optionalInt(args, "threads") ?: defaults.threads,
          outputDir = CliArgs.optionalString(args, "outputDir") ?: defaults.outputDir,
          trainKillsCsv =
              CliArgs.optionalString(args, "trainKillsCsv")
                  ?: CliArgs.optionalString(args, "accidentsCsv")
                  ?: defaults.trainKillsCsv,
          scoreKillsCsv = CliArgs.optionalString(args, "scoreKillsCsv"),
      ))
}
