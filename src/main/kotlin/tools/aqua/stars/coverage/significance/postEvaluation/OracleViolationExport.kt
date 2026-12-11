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
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.transactions.transaction
import tools.aqua.stars.coverage.significance.db.tables.ScenarioMutantOutcomesTable

/**
 * Thresholds of one TTC or TG oracle (D1, D12, D13): a run violates it when the front or the rear
 * value falls below its threshold.
 *
 * @property oracle `ttc` or `tg`.
 * @property front Threshold for the vehicle in front on the ego's lane (s).
 * @property rear Threshold for the vehicle behind on the ego's lane (s).
 * @property rearMode `always` or `after_lane_change` (D14).
 * @property source Where the values come from: `default`, `arguments` or the path of `chosen.json`.
 */
@Serializable
data class OracleThresholds(
    val oracle: String,
    val front: Float,
    val rear: Float,
    val rearMode: String,
    val source: String,
) {
  init {
    require(oracle in OracleViolationExport.DEFAULT_THRESHOLDS) { "Unknown oracle $oracle" }
    require(rearMode in REAR_MODES) { "rearMode must be one of $REAR_MODES, not $rearMode" }
  }

  /** The front and rear measures of this oracle and their thresholds. */
  val measures: List<Pair<OracleMeasure, Float>>
    get() {
      val ofOracle = OracleMeasure.entries.filter { it.oracle == oracle }
      fun pick(side: String, mode: String) = ofOracle.single { it.side == side && it.mode == mode }
      return listOf(pick("front", "always") to front, pick("rear", rearMode) to rear)
    }
}

/** Rear modes an oracle can use. */
private val REAR_MODES = setOf("always", "after_lane_change")

/**
 * Contents of `thresholds.json`, next to `violations.csv`.
 *
 * @property thresholds The oracle's thresholds.
 * @property rows Rows written to `violations.csv`.
 * @property controllers Controllers with at least one row, the baseline included.
 * @property generatedAt Export time (ISO-8601, UTC).
 * @property seconds Wall-clock time of the export.
 */
@Serializable
data class OracleViolationInfo(
    val thresholds: OracleThresholds,
    val rows: Long,
    val controllers: Int,
    val generatedAt: String,
    val seconds: Double,
)

/**
 * Exports the rows of [ScenarioMutantOutcomesTable] that violate a TTC or TG oracle, for the tree
 * learner (`scripts/start_scenario_trees/`) and the draw experiments.
 *
 * `violations.csv` starts with the same two key columns as `accidents.csv` of [MutantFailureExport]
 * (`scenario_config_id`, `controller_id`), so both consumers read either file. Every controller is
 * exported, the baseline too; the D9 filter is applied downstream, as for the accidents. The
 * measure values follow, for inspection.
 */
object OracleViolationExport {

  /** Default output folder; the files go to `<dir>/<oracle>/`. */
  const val DEFAULT_OUTPUT_DIR: String = "postEvaluation/oracle_violations"

  /** Default rear mode (D14). */
  const val DEFAULT_REAR_MODE: String = "after_lane_change"

  /** Default front and rear thresholds per oracle (D12, D13). */
  val DEFAULT_THRESHOLDS: Map<String, Pair<Float, Float>> =
      mapOf("ttc" to (1.5f to 1.5f), "tg" to (0.8f to 0.5f))

  private const val FETCH_SIZE = 50_000
  private val json = Json {
    prettyPrint = true
    encodeDefaults = true
  }

  /**
   * Reads the combined choice of [oracle] and [rearMode] from `chosen.json` of [ThresholdSweep].
   *
   * @param chosenJson Path of `chosen.json`.
   * @param oracle `ttc` or `tg`.
   * @param rearMode Rear mode of the combined choice.
   * @return The thresholds of that choice.
   */
  fun fromSweep(chosenJson: File, oracle: String, rearMode: String): OracleThresholds {
    require(chosenJson.isFile) { "$chosenJson not found; run ./gradlew runThresholdSweep first" }
    val chosen = Json.decodeFromString(ChosenThresholds.serializer(), chosenJson.readText())
    val c =
        chosen.combined.singleOrNull { it.oracle == oracle && it.rearMode == rearMode }
            ?: error("$chosenJson has no combined choice for $oracle with rear mode $rearMode")
    if (!c.withinLimit) {
      println(
          "WARNING: the combined $oracle choice removes ${c.combinedPoolLoss} of the scenarios, " +
              "above the limit ${chosen.maxPoolLoss}")
    }
    return OracleThresholds(oracle, c.front, c.rear, rearMode, chosenJson.path)
  }

  /**
   * Runs the export and writes `violations.csv` and `thresholds.json` to `<outputDir>/<oracle>/`.
   *
   * @param thresholds The oracle to export.
   * @param outputDir Parent folder.
   * @return The folder written to.
   */
  fun run(thresholds: OracleThresholds, outputDir: String = DEFAULT_OUTPUT_DIR): File {
    val start = System.nanoTime()
    val measures = thresholds.measures
    println(
        "Oracle ${thresholds.oracle}: " +
            measures.joinToString(" OR ") { (m, t) -> "${m.column.name} < $t" })

    val dir = File(outputDir, thresholds.oracle).apply { mkdirs() }
    val t = ScenarioMutantOutcomesTable
    val columns = listOf(t.scenarioConfigId, t.mutantId) + measures.map { it.first.column }
    val condition: Op<Boolean> =
        measures
            .map<Pair<OracleMeasure, Float>, Op<Boolean>> { (m, th) -> m.column less th }
            .reduce { a, b -> a or b }
    var rows = 0L
    val controllers = HashSet<Int>()
    File(dir, "violations.csv").bufferedWriter().use { out ->
      out.appendLine(
          Csv.line(
              listOf("scenario_config_id", "controller_id") +
                  measures.map { it.first.column.name }))
      transaction {
        t.select(columns)
            .where { condition }
            .fetchSize(FETCH_SIZE)
            .forEach { r ->
              out.appendLine(
                  Csv.line(
                      listOf(r[t.scenarioConfigId], r[t.mutantId]) +
                          measures.map { r[it.first.column] }))
              controllers += r[t.mutantId]
              if (++rows % PROGRESS_EVERY_ROWS == 0L) println("  $rows rows")
            }
      }
    }

    val info =
        OracleViolationInfo(
            thresholds = thresholds,
            rows = rows,
            controllers = controllers.size,
            generatedAt = Instant.now().toString(),
            seconds = (System.nanoTime() - start) / 1e9)
    File(dir, "thresholds.json")
        .writeText(json.encodeToString(OracleViolationInfo.serializer(), info))
    println(
        "Wrote $rows rows of ${controllers.size} controllers to ${dir.absolutePath} " +
            "in %.1f s".format(info.seconds))
    return dir
  }

  private const val PROGRESS_EVERY_ROWS = 1_000_000L
}
