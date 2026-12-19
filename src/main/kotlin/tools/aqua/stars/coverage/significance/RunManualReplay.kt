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
 *   computed by the same [ScenarioMutantOutcomeMetric] on the same ticks, plus the vehicles whose
 *   blinker is on.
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
  val evaluated = ticks.filter { hook.evaluate(it) == EvaluationHookResult.OK }
  val values = evaluated.map { metric.evaluate(it) }
  val blinkers =
      evaluated.map { tick ->
        tick.vehiclesInTick
            .filter { it.signalsToward(1) || it.signalsToward(-1) }
            .joinToString(" ") {
              val side =
                  (if (it.signalsToward(1)) "L" else "") + (if (it.signalsToward(-1)) "R" else "")
              "${it.vehicleId}:$side"
            }
      }

  valuesFile.writeText(
      "scenario $scenarioId (${scenario.humanReadableScenarioId}), mutant number " +
          "${mutant.mutantNumber} (id $mutantId, ${mutant.className})\n" +
          "TTC/TG in seconds, columns ending in _m in metres, '-' = not finite (no vehicle or " +
          "not closing in); lc = within ${ScenarioMutantOutcomeMetric.LC_WINDOW_TICKS} ticks " +
          "after an ego lane change; lc_* values stand on the tick the ego's lane changed and " +
          "describe the tick before; blinkers = vehicles with a blinker on (L left, R right); " +
          "the last row is the minimum, as stored in scenario_mutant_outcomes.\n\n" +
          formatTickValues(values, blinkers))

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
 * @param blinkers If not null, one text per tick, printed left-aligned as a last `blinkers` column.
 * @return The table, one line per row.
 */
internal fun formatTickValues(
    values: List<ScenarioMutantOutcomeMetric.TickValues>,
    blinkers: List<String>? = null,
): String {
  val names = values.firstOrNull()?.timeValues?.map { it.first } ?: return "no ticks\n"
  val header = listOf("t_s", "lane", "speed", "lc", "accident") + names
  val table = numericTable(values, header, names)
  val widths = header.indices.map { c -> table.maxOf { it[c].length } }
  return table
      .mapIndexed { r, row ->
        val cells = row.mapIndexed { c, cell -> cell.padStart(widths[c]) }
        val extra =
            when {
              blinkers == null -> emptyList()
              r == 0 -> listOf("blinkers")
              else -> listOf(blinkers.getOrElse(r - 1) { "" })
            }
        (cells + extra).joinToString("  ").trimEnd() + "\n"
      }
      .joinToString("")
}

/** The header row, one row per tick and the `min` row, as text cells. */
private fun numericTable(
    values: List<ScenarioMutantOutcomeMetric.TickValues>,
    header: List<String>,
    names: List<String>,
): List<List<String>> {
  fun fmt(v: Float?) = v?.let { "%.3f".format(java.util.Locale.ROOT, it) } ?: "-"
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
  return listOf(header) + rows + listOf(minRow)
}
