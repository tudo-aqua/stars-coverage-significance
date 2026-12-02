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

package tools.aqua.stars.coverage.significance.postEvaluation

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import tools.aqua.stars.coverage.significance.POST_EVALUATION_BASE_DIR
import tools.aqua.stars.coverage.significance.tickEvaluation.distinctMutantFailuresFiltered
import tools.aqua.stars.coverage.significance.tickEvaluation.scenarioIds
import tools.aqua.stars.coverage.significance.utils.ConsoleProgress

/**
 * Creates a heatmap of the number of mutants killed by each scenario compared to the scenarios
 * themselves.
 */
object ScenarioByScenarioCrossTable {

  /** Evaluates the scenario by scenario cross table. */
  fun evaluate() = runBlocking {
    val consoleProgress = ConsoleProgress(total = scenarioIds.size * scenarioIds.size)
    println("Starting ScenarioByScenarioCrossTable.")
    val heatmap =
        Array(scenarioIds.size) { Array<Triple<Int, Int, Int>?>(scenarioIds.size) { null } }

    scenarioIds
        .mapIndexed { outerIndex, outerScenarioId ->
          async(Dispatchers.Default) {
            val distinctMutantsKilledByOuterScenario =
                distinctMutantFailuresFiltered
                    .filter { it.currentTSCInstance == outerScenarioId }
                    .map { it.mutantID }
                    .toSet()

            scenarioIds.forEachIndexed { innerIndex, innerScenarioId ->
              val distinctMutantsKilledByInnerScenario =
                  distinctMutantFailuresFiltered
                      .filter { it.currentTSCInstance == innerScenarioId }
                      .map { it.mutantID }
                      .toSet()

              val difference =
                  distinctMutantsKilledByOuterScenario - distinctMutantsKilledByInnerScenario
              heatmap[outerIndex][innerIndex] =
                  Triple(outerScenarioId, innerScenarioId, difference.size)

              consoleProgress.step("Running scenario $outerIndex in $innerIndex")
            }
          }
        }
        .awaitAll()

    val rowSortedHeatmap = heatmap.sortedBy { row -> row.sumOf { it!!.third } }

    val columnOrder =
        scenarioIds.indices.sortedBy { columnIndex ->
          rowSortedHeatmap.sumOf { row -> row[columnIndex]!!.third }
        }

    val fullySortedHeatmap =
        rowSortedHeatmap
            .map { row -> columnOrder.map { columnIndex -> row[columnIndex]!! }.toTypedArray() }
            .toTypedArray()

    val csvFileName = "scenario_by_scenario_cross_table.csv"
    val path: Path =
        Path.of(
            POST_EVALUATION_BASE_DIR,
            "scenario_by_scenario_cross_table",
            csvFileName,
        )
    Files.createDirectories(path.parent)

    val sortedColumnScenarioIds = fullySortedHeatmap.first().map { it.second }
    val csvString =
        fullySortedHeatmap.joinToString(
            prefix =
                "x, ${sortedColumnScenarioIds.joinToString(separator = ",") { it.toString() }}\n",
            separator = "\n") { row ->
              row.joinToString(prefix = "${row.first().first},", separator = ",") {
                it.third.toString()
              }
            }

    path.writeText(csvString)
    println("Finished ScenarioByScenarioCrossTable.")
  }
}
