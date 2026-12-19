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

import java.io.File
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.count
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import tools.aqua.stars.coverage.significance.AI_PILOT_CLASS_NAME
import tools.aqua.stars.coverage.significance.db.tables.MutantsTable
import tools.aqua.stars.coverage.significance.db.tables.ScenarioMutantOutcomesTable
import tools.aqua.stars.coverage.significance.db.tables.ScenarioStartingConfigurationTable
import tools.aqua.stars.sumo.mutants.AutopilotMutants

/**
 * One controller of [MutantsTable] with its accident count and, for a mutant, what its mutation
 * changed (see [MutantSourceDiff]).
 *
 * @property id Id in [MutantsTable].
 * @property number `mutant_number` (`-1` for the baseline).
 * @property className Class name of the controller.
 * @property role `baseline`, `aipilot` or `mutant`.
 * @property operator Mutation operator, empty for the baseline and AiPilot.
 * @property line Line of the mutation in the unmutated `Autopilot.kt`, or `null`.
 * @property oldValue Code the mutation replaced, empty if unknown.
 * @property newValue Code the mutation put in its place, empty if unknown.
 * @property diff The change against `Autopilot.kt` as diff lines, empty if unknown.
 * @property rows Rows of [ScenarioMutantOutcomesTable] for this controller.
 * @property accidents Rows with `accident_any`, before the baseline filter (D9).
 */
@Serializable
data class ControllerInfo(
    val id: Int,
    val number: Int,
    val className: String,
    val role: String,
    val operator: String,
    val line: Int?,
    val oldValue: String,
    val newValue: String,
    val diff: List<DiffLine>,
    val rows: Long,
    val accidents: Int,
)

/**
 * One starting scenario in which at least one controller had an accident.
 *
 * @property id Id in [ScenarioStartingConfigurationTable].
 * @property name `humanReadableScenarioId`.
 * @property enumerationIndex Index in the generator's enumeration.
 * @property positionDrawIndex Position draw of the scenario's speed configuration.
 */
@Serializable
data class FailingScenario(
    val id: Int,
    val name: String,
    val enumerationIndex: Long,
    val positionDrawIndex: Int,
)

/**
 * Content of `data.json` / `data.js`, read by `postEvaluation/mutant_failures/index.html`.
 *
 * @property generatedAt Export time (ISO-8601, UTC).
 * @property scenarioCount Rows of [ScenarioStartingConfigurationTable].
 * @property controllers Every controller, including the baseline and AiPilot.
 * @property scenarios Every scenario with at least one accident row.
 * @property accidents One `[scenarioId, controllerId, firstAccidentTick]` triple per accident row
 *   (`-1` if the tick is unknown).
 */
@Serializable
data class MutantFailureData(
    val generatedAt: String,
    val scenarioCount: Long,
    val controllers: List<ControllerInfo>,
    val scenarios: List<FailingScenario>,
    val accidents: List<List<Long>>,
)

/**
 * Exports the accident (G0) outcomes of [ScenarioMutantOutcomesTable] for the static report in
 * `postEvaluation/mutant_failures/index.html`.
 *
 * The table has one row per (scenario, controller), far too many to download. The export therefore
 * keeps only the rows with an accident, plus per-controller row counts (one grouped scan) so that
 * the report can show shares and flag missing rows. The D9 baseline filter is applied in the
 * report, not here, so the files hold the raw accident rows.
 */
object MutantFailureExport {

  /** Default output folder; `index.html` in it is checked in, the data files are not. */
  const val DEFAULT_OUTPUT_DIR: String = "postEvaluation/mutant_failures"

  /** Default folder of the generated `AutopilotMutant<N>.kt` files. */
  const val DEFAULT_MUTANT_SOURCE_DIR: String = "src/main/kotlin/tools/aqua/stars/sumo/mutants"

  /** Default path of the unmutated autopilot the mutants are diffed against. */
  const val DEFAULT_AUTOPILOT_SOURCE: String = "src/main/kotlin/tools/aqua/stars/sumo/Autopilot.kt"

  private const val FETCH_SIZE = 10_000
  private const val SCENARIO_CHUNK = 5_000
  private const val UNKNOWN_TICK = -1L
  private const val ROLE_BASELINE = "baseline"
  private const val ROLE_AI_PILOT = "aipilot"
  private const val ROLE_MUTANT = "mutant"

  private val json = Json { encodeDefaults = true }

  /** Operator name per mutant number, from the generated registry. */
  private val operatorByNumber: Map<Int, String> =
      listOf(
              "ArithmeticReplacementOperator" to
                  AutopilotMutants.arithmeticReplacementOperatorMutants,
              "LiteralOffByOneOperator" to AutopilotMutants.literalOffByOneOperatorMutants,
              "LiteralScaleOperator" to AutopilotMutants.literalScaleOperatorMutants,
              "LogicalReplacementOperator" to AutopilotMutants.logicalReplacementOperatorMutants,
              "UnaryRemovalOperator" to AutopilotMutants.unaryRemovalOperatorMutants,
          )
          .flatMap { (op, mutants) -> mutants.map { it.first to op } }
          .toMap()

  /**
   * Runs the export and writes `controllers.csv`, `accidents.csv`, `scenarios.csv`, `data.json` and
   * `data.js` to [outputDir].
   *
   * @param outputDir Folder to write to (created if missing).
   * @param mutantSourceDir Folder of the generated mutant sources, for the mutation details.
   * @param autopilotSource The unmutated `Autopilot.kt`, to diff each mutant against.
   */
  fun run(
      outputDir: String = DEFAULT_OUTPUT_DIR,
      mutantSourceDir: String = DEFAULT_MUTANT_SOURCE_DIR,
      autopilotSource: String = DEFAULT_AUTOPILOT_SOURCE,
  ) {
    val start = System.nanoTime()
    val scenarioCount = transaction { ScenarioStartingConfigurationTable.selectAll().count() }
    log(start, "$scenarioCount scenarios")

    val rowsPerController = loadRowCounts()
    log(start, "row counts of ${rowsPerController.size} controllers")

    val accidentRows = loadAccidentRows()
    log(start, "${accidentRows.size} accident rows")

    val scenarioIds = accidentRows.map { it.scenarioId }.distinct().sorted()
    val scenarios = loadScenarios(scenarioIds)
    log(start, "${scenarios.size} scenarios with an accident")

    val accidentsPerController = accidentRows.groupingBy { it.controllerId }.eachCount()
    val controllers =
        loadControllers(File(mutantSourceDir), File(autopilotSource)).map {
          it.copy(
              rows = rowsPerController[it.id] ?: 0L,
              accidents = accidentsPerController[it.id] ?: 0,
          )
        }
    warnAboutMissingRows(controllers, scenarioCount)
    warnAboutMissingDiffs(controllers)

    val data =
        MutantFailureData(
            generatedAt = Instant.now().toString(),
            scenarioCount = scenarioCount,
            controllers = controllers,
            scenarios = scenarios,
            accidents =
                accidentRows.map {
                  listOf(
                      it.scenarioId.toLong(),
                      it.controllerId.toLong(),
                      it.firstAccidentTick ?: UNKNOWN_TICK)
                },
        )
    write(File(outputDir), data, accidentRows)
    log(start, "wrote ${File(outputDir).absolutePath}")
  }

  /**
   * One accident row of [ScenarioMutantOutcomesTable], with the oracle columns kept for the CSV.
   */
  private data class AccidentRow(
      val scenarioId: Int,
      val controllerId: Int,
      val firstAccidentTick: Long?,
      val nLaneChanges: Long,
      val nTicks: Long,
      val minFrontTtc: Float?,
      val minFrontTg: Float?,
      val minRearTtcAfterLc: Float?,
      val minRearTgAfterLc: Float?,
      val minLcTargetTg: Float?,
      val minLcFarGap: Float?,
      val minLcFarSignalGap: Float?,
  )

  /** Rows per controller, in one grouped scan of the whole table. */
  private fun loadRowCounts(): Map<Int, Long> = transaction {
    val t = ScenarioMutantOutcomesTable
    val n = t.scenarioConfigId.count()
    t.select(t.mutantId, n).groupBy(t.mutantId).associate { it[t.mutantId] to it[n] }
  }

  /** Every row with an accident, of every controller. */
  private fun loadAccidentRows(): List<AccidentRow> = transaction {
    val t = ScenarioMutantOutcomesTable
    t.select(
            t.scenarioConfigId,
            t.mutantId,
            t.firstAccidentTick,
            t.nLaneChanges,
            t.nTicks,
            t.minFrontTtc,
            t.minFrontTg,
            t.minRearTtcAfterLc,
            t.minRearTgAfterLc,
            t.minLcTargetTg,
            t.minLcFarGap,
            t.minLcFarSignalGap,
        )
        .where { t.accidentAny eq true }
        .fetchSize(FETCH_SIZE)
        .map {
          AccidentRow(
              scenarioId = it[t.scenarioConfigId],
              controllerId = it[t.mutantId],
              firstAccidentTick = it[t.firstAccidentTick],
              nLaneChanges = it[t.nLaneChanges],
              nTicks = it[t.nTicks],
              minFrontTtc = it[t.minFrontTtc],
              minFrontTg = it[t.minFrontTg],
              minRearTtcAfterLc = it[t.minRearTtcAfterLc],
              minRearTgAfterLc = it[t.minRearTgAfterLc],
              minLcTargetTg = it[t.minLcTargetTg],
              minLcFarGap = it[t.minLcFarGap],
              minLcFarSignalGap = it[t.minLcFarSignalGap],
          )
        }
  }

  /** Scenario details for [ids], queried in chunks. */
  private fun loadScenarios(ids: List<Int>): List<FailingScenario> = transaction {
    val sc = ScenarioStartingConfigurationTable
    ids.chunked(SCENARIO_CHUNK).flatMap { chunk ->
      sc.select(sc.id, sc.humanReadableScenarioId, sc.enumerationIndex, sc.positionDrawIndex)
          .where { sc.id inList chunk }
          .map {
            FailingScenario(
                id = it[sc.id].value,
                name = it[sc.humanReadableScenarioId],
                enumerationIndex = it[sc.enumerationIndex],
                positionDrawIndex = it[sc.positionDrawIndex],
            )
          }
    }
  }

  /** Every controller with its role and mutation details; counts are filled in by [run]. */
  private fun loadControllers(sourceDir: File, autopilot: File): List<ControllerInfo> =
      transaction {
        val original = autopilot.readLines()
        MutantsTable.select(MutantsTable.id, MutantsTable.mutantNumber, MutantsTable.className)
            .map {
              val number = it[MutantsTable.mutantNumber]
              val className = it[MutantsTable.className]
              val role =
                  when {
                    number == -1 -> ROLE_BASELINE
                    className == AI_PILOT_CLASS_NAME -> ROLE_AI_PILOT
                    else -> ROLE_MUTANT
                  }
              val mutation =
                  if (role == ROLE_MUTANT)
                      MutantSourceDiff.read(File(sourceDir, "$className.kt"), original)
                  else null
              ControllerInfo(
                  id = it[MutantsTable.id].value,
                  number = number,
                  className = className,
                  role = role,
                  operator = mutation?.operator ?: operatorByNumber[number].orEmpty(),
                  line = mutation?.line,
                  oldValue = mutation?.oldValue.orEmpty(),
                  newValue = mutation?.newValue.orEmpty(),
                  diff = mutation?.diff.orEmpty(),
                  rows = 0L,
                  accidents = 0,
              )
            }
            .sortedBy { it.id }
      }

  private fun warnAboutMissingDiffs(controllers: List<ControllerInfo>) {
    val missing = controllers.filter { it.role == ROLE_MUTANT && it.diff.isEmpty() }
    if (missing.isNotEmpty()) {
      println(
          "WARNING: no diff for ${missing.size} mutants (source missing, or generated from another " +
              "Autopilot.kt): " +
              missing.take(10).joinToString { it.className })
    }
  }

  private fun warnAboutMissingRows(controllers: List<ControllerInfo>, scenarioCount: Long) {
    val incomplete = controllers.filter { it.rows != scenarioCount }
    if (incomplete.isNotEmpty()) {
      // Missing rows count as "no accident" in the report; say so instead of hiding it.
      println(
          "WARNING: ${incomplete.size} controllers do not have one row per scenario: " +
              incomplete.take(10).joinToString { "${it.className}=${it.rows}" })
    }
  }

  private fun write(dir: File, data: MutantFailureData, accidentRows: List<AccidentRow>) {
    dir.mkdirs()
    val dataJson = json.encodeToString(MutantFailureData.serializer(), data)
    File(dir, "data.json").writeText(dataJson)
    // A script file loads from file:// as well, where fetch() of data.json is blocked.
    File(dir, "data.js").writeText("window.MUTANT_FAILURES = $dataJson;\n")

    File(dir, "controllers.csv")
        .writeText(
            Csv.table(
                listOf(
                    "controller_id",
                    "mutant_number",
                    "class_name",
                    "role",
                    "operator",
                    "line",
                    "old_value",
                    "new_value",
                    "code_before",
                    "code_after",
                    "rows",
                    "accidents"),
                data.controllers.map {
                  listOf(
                      it.id,
                      it.number,
                      it.className,
                      it.role,
                      it.operator,
                      it.line,
                      it.oldValue,
                      it.newValue,
                      codeLines(it.diff, "-"),
                      codeLines(it.diff, "+"),
                      it.rows,
                      it.accidents)
                }))
    File(dir, "accidents.csv")
        .writeText(
            Csv.table(
                listOf(
                    "scenario_config_id",
                    "controller_id",
                    "first_accident_tick",
                    "n_lane_changes",
                    "n_ticks",
                    "min_front_ttc",
                    "min_front_tg",
                    "min_rear_ttc_after_lc",
                    "min_rear_tg_after_lc",
                    "min_lc_target_tg_s",
                    "min_lc_far_gap_m",
                    "min_lc_far_signal_gap_m"),
                accidentRows.map {
                  listOf(
                      it.scenarioId,
                      it.controllerId,
                      it.firstAccidentTick,
                      it.nLaneChanges,
                      it.nTicks,
                      it.minFrontTtc,
                      it.minFrontTg,
                      it.minRearTtcAfterLc,
                      it.minRearTgAfterLc,
                      it.minLcTargetTg,
                      it.minLcFarGap,
                      it.minLcFarSignalGap)
                }))
    File(dir, "scenarios.csv")
        .writeText(
            Csv.table(
                listOf(
                    "scenario_config_id",
                    "human_readable_scenario_id",
                    "enumeration_index",
                    "position_draw_index"),
                data.scenarios.map {
                  listOf(it.id, it.name, it.enumerationIndex, it.positionDrawIndex)
                }))
  }

  /** The [kind] lines of [diff], trimmed and joined by newlines. */
  private fun codeLines(diff: List<DiffLine>, kind: String): String =
      diff.filter { it.kind == kind }.joinToString("\n") { it.text.trim() }

  private fun log(startNanos: Long, message: String) =
      println("[%7.1f s] %s".format((System.nanoTime() - startNanos) / 1e9, message))
}
