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

import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import tools.aqua.stars.core.hooks.EvaluationHookResult
import tools.aqua.stars.coverage.significance.db.DbBootstrap
import tools.aqua.stars.coverage.significance.db.repositories.MutantsRepository
import tools.aqua.stars.coverage.significance.db.repositories.ScenarioStartingConfigurationRepository
import tools.aqua.stars.coverage.significance.hooks.MaxSecondsEvaluationHook
import tools.aqua.stars.coverage.significance.metrics.ScenarioMutantOutcomeMetric
import tools.aqua.stars.coverage.significance.utils.CliArgs
import tools.aqua.stars.data.sumo.libSumo.LibsumoDynamicDataCollector
import tools.aqua.stars.data.sumo.libSumo.LibsumoVersion

/**
 * Re-simulates one (scenario, mutant) run exactly like the evaluation worker does and writes, to
 * `<outputDir>/scenario_<id>_mutant_<number>.*`:
 * - `.fcd.xml`: an FCD trace to watch the run in `sumo-gui`, from inside `sumoData/fcdReplay`:
 *   `python fcdReplay.py -k fcdReplay.sumocfg -f <file>.fcd.xml`.
 * - `.values.txt`: per tick, the values whose minimum the `min_*` columns of
 *   `scenario_mutant_outcomes` hold (the `rear_ttc` column lists every value of `min_rear_ttc`),
 *   computed by the same [ScenarioMutantOutcomeMetric] on the same ticks.
 *
 * Nothing is written to the database.
 *
 * @param args `--scenarioId=<id>`, plus `--mutantNumber=<n>` (`mutants.mutant_number`) or
 *   `--mutantId=<id>` (`mutants.id`), optionally `--outputDir=<dir>` (default [FCD_DIR]).
 */
fun main(args: Array<String>) {
  LibsumoVersion.requireMatching()
  DbBootstrap.connect()

  val scenarioId = CliArgs.requireInt(args, "scenarioId")
  val mutant =
      CliArgs.optionalInt(args, "mutantNumber")?.let {
        checkNotNull(MutantsRepository.getByNumber(it)) { "Unknown mutant number $it" }
      }
          ?: CliArgs.requireInt(args, "mutantId").let {
            checkNotNull(MutantsRepository.getById(it)) { "Unknown mutant id $it" }
          }
  val mutantId = checkNotNull(mutant.id)
  val scenario =
      checkNotNull(ScenarioStartingConfigurationRepository.getById(scenarioId)) {
        "Unknown scenario $scenarioId"
      }

  val outputDir = Path(CliArgs.optionalString(args, "outputDir") ?: FCD_DIR).createDirectories()
  val baseName = "scenario_${scenarioId}_mutant_${mutant.mutantNumber}"
  val fcdFile = outputDir.resolve("$baseName.fcd.xml")
  val valuesFile = outputDir.resolve("$baseName.values.txt")

  val collector = LibsumoDynamicDataCollector()
  val ticks =
      collector.runGeneratedScenario(
          runId = 0,
          scenario = scenario,
          mutantId = mutantId,
          maxLengthOfScenarioInSeconds = MAX_LENGTH_OF_SCENARIO_IN_SECONDS,
          mutantNumber = mutant.mutantNumber,
          fcdOutputFile = fcdFile)
  collector.lastControllerError?.let { System.err.println(it) }

  // The ticks the evaluation worker's hook lets through to the metric, in the same order.
  val hook = MaxSecondsEvaluationHook(maxSeconds = MAX_LENGTH_OF_SCENARIO_IN_SECONDS.toInt())
  val metric = ScenarioMutantOutcomeMetric()
  val values =
      ticks.filter { hook.evaluate(it) == EvaluationHookResult.OK }.map { metric.evaluate(it) }

  valuesFile.writeText(
      "scenario $scenarioId (${scenario.humanReadableScenarioId}), mutant number " +
          "${mutant.mutantNumber} (id $mutantId, ${mutant.className})\n" +
          "TTC/TG in seconds, '-' = not finite (no vehicle or not closing in); " +
          "lc = within ${ScenarioMutantOutcomeMetric.LC_WINDOW_TICKS} ticks after an ego lane " +
          "change; the last row is the minimum, as stored in scenario_mutant_outcomes.\n\n" +
          formatTickValues(values))

  println(
      """
      Wrote $valuesFile
      Wrote $fcdFile
      Replay it from inside $FCD_DIR:
        python fcdReplay.py -k fcdReplay.sumocfg -f ${fcdFile.toAbsolutePath()}
      """
          .trimIndent())
}

/**
 * Formats [values] as a fixed-width table with one row per tick and a final `min` row.
 *
 * @param values The per-tick values of one run, in tick order.
 * @return The table, one line per row.
 */
internal fun formatTickValues(values: List<ScenarioMutantOutcomeMetric.TickValues>): String {
  fun fmt(v: Float?) = v?.let { "%.3f".format(java.util.Locale.ROOT, it) } ?: "-"

  val names = values.firstOrNull()?.timeValues?.map { it.first } ?: return "no ticks\n"
  val header = listOf("t_s", "lane", "speed", "lc", "accident") + names
  val rows =
      values.map { v ->
        listOf(
            "%.1f".format(java.util.Locale.ROOT, v.tickTimeMillis / 1_000.0),
            v.egoLane.toString(),
            fmt(v.egoSpeedMps),
            if (v.inLaneChangeWindow) "x" else "",
            if (v.egoInAccident) "x" else "") + v.timeValues.map { fmt(it.second) }
      }
  val minRow =
      listOf("min", "", "", "", "") +
          names.indices.map { i -> fmt(values.mapNotNull { it.timeValues[i].second }.minOrNull()) }
  val table = listOf(header) + rows + listOf(minRow)
  val widths = header.indices.map { c -> table.maxOf { it[c].length } }
  return table.joinToString("") { row ->
    row.mapIndexed { c, cell -> cell.padStart(widths[c]) }.joinToString("  ") + "\n"
  }
}
