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

import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import tools.aqua.stars.coverage.significance.db.tables.ScenarioStartingConfigurationTable
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.BOTTOM_ROW
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GRID_SIZE
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridTrafficScenarioGenerator
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridVehicleType
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.LEFT_LANE
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.MIDDLE_ROW
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.RIGHT_LANE
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.TOP_ROW
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.cellIndex
import tools.aqua.stars.coverage.significance.metrics.SurroundingTimes

/**
 * Content of `features.json`, written next to `features.csv.gz` and read by
 * `scripts/start_scenario_trees/learn_start_scenario_trees.py`.
 *
 * @property generatedAt Export time (ISO-8601, UTC).
 * @property rowCount Rows of `features.csv.gz`, one per starting scenario.
 * @property featureFile File name of the feature table.
 * @property keyColumns Columns that identify a scenario; never tree input.
 * @property featureGroups Feature columns by group, in file order. The tree script switches whole
 *   groups on and off.
 * @property vehicleLengthMeters Vehicle length used for the bumper gaps.
 * @property ttcNotClosingSeconds Value written as TTC where a vehicle is present but not closing in
 *   (an empty field means "no vehicle").
 */
@Serializable
data class StartScenarioFeatureInfo(
    val generatedAt: String,
    val rowCount: Long,
    val featureFile: String,
    val keyColumns: List<String>,
    val featureGroups: Map<String, List<String>>,
    val vehicleLengthMeters: Double,
    val ttcNotClosingSeconds: Double,
)

/**
 * Exports one feature row per starting scenario for the decision trees of `docs/test-bed-plan.md`
 * step C.
 *
 * No per-tick data are stored any more, so the features come from the start configuration in
 * [ScenarioStartingConfigurationTable]: the state at tick 0 is identical for every controller
 * (`NOTES.md`). Feature groups:
 * - `ego`: the ego lane, its speed and the number of lanes left and right of it.
 * - `relative-kinematics`: for each slot around the ego (row rear, beside or front times lane
 *   offset `r2`, `r1`, `own`, `l1`, `l2`, without the ego's own cell), whether a vehicle is
 *   present, its speed minus the ego's, and the gap. Behind and ahead the gap is the bumper gap;
 *   beside it is the signed offset of the front bumpers (positive when the vehicle is further
 *   ahead). All fields of a slot whose lane does not exist are empty, so `present` is 1, 0 or
 *   empty.
 * - `relative-time-gaps`: TTC and time gap for every slot, as defined in [SurroundingTimes]. A
 *   present vehicle that is not closing in gets the TTC [ttcNotClosingSeconds] instead of an empty
 *   field, so that a tree can tell it apart from "no vehicle". A beside vehicle uses its bumper
 *   clearance, `0` when the boxes overlap (TTC and time gap `0`, as in the trace metric); with a
 *   clearance it counts as ahead or behind by the sign of its offset.
 * - `raw-grid`: the start speed (km/h) of each of the nine absolute cells, empty when the cell is
 *   empty and for the ego's own cell (`ego_lane` tells those apart).
 *
 * Positions are front-bumper positions as stored by the generator.
 */
object StartScenarioFeatureExport {

  /** Default output folder. */
  const val DEFAULT_OUTPUT_DIR: String = "postEvaluation/start_scenario_trees/data"

  /** Default TTC (s) for a present vehicle that is not closing in. */
  const val DEFAULT_TTC_NOT_CLOSING_SECONDS: Double = 1.0e4

  /** File name of the feature table. */
  const val FEATURE_FILE: String = "features.csv.gz"

  /** File name of the column description. */
  const val INFO_FILE: String = "features.json"

  private const val PAGE_SIZE = 50_000
  private const val KMH_PER_MPS = 3.6
  private const val LOG_EVERY_ROWS = 200_000L

  private val json = Json {
    prettyPrint = true
    encodeDefaults = true
  }

  private val rowNames = mapOf(BOTTOM_ROW to "rear", MIDDLE_ROW to "beside", TOP_ROW to "front")
  private val laneNames = mapOf(RIGHT_LANE to "right", 1 to "center", LEFT_LANE to "left")
  private val offsetNames = mapOf(-2 to "r2", -1 to "r1", 0 to "own", 1 to "l1", 2 to "l2")

  /** A position relative to the ego: grid row and lane offset (positive is left). */
  private data class Slot(val row: Int, val offset: Int) {
    val name: String = "${rowNames.getValue(row)}_${offsetNames.getValue(offset)}"
  }

  private val slots: List<Slot> =
      (BOTTOM_ROW..TOP_ROW).flatMap { row ->
        (-(GRID_SIZE - 1)..(GRID_SIZE - 1))
            .filter { offset -> !(row == MIDDLE_ROW && offset == 0) }
            .map { offset -> Slot(row, offset) }
      }

  private val keyColumns = listOf("scenario_config_id", "enumeration_index", "position_draw_index")

  private val featureGroups: Map<String, List<String>> =
      linkedMapOf(
          "ego" to listOf("ego_lane", "ego_speed_mps", "lanes_left", "lanes_right"),
          "relative-kinematics" to
              slots.flatMap {
                listOf("${it.name}_present", "${it.name}_speed_diff_mps", "${it.name}_gap_m")
              },
          "relative-time-gaps" to slots.flatMap { listOf("${it.name}_ttc_s", "${it.name}_tg_s") },
          "raw-grid" to
              (BOTTOM_ROW..TOP_ROW).flatMap { row ->
                (RIGHT_LANE..LEFT_LANE).map { lane ->
                  "cell_${rowNames.getValue(row)}_${laneNames.getValue(lane)}_speed_kmh"
                }
              },
      )

  /**
   * Writes [FEATURE_FILE] and [INFO_FILE] to [outputDir].
   *
   * @param outputDir Folder to write to (created if missing).
   * @param ttcNotClosingSeconds TTC written for a present vehicle that is not closing in.
   * @param vehicleLengthMeters Vehicle length for the bumper gaps; defaults to the generator's.
   */
  fun run(
      outputDir: String = DEFAULT_OUTPUT_DIR,
      ttcNotClosingSeconds: Double = DEFAULT_TTC_NOT_CLOSING_SECONDS,
      vehicleLengthMeters: Double = GridTrafficScenarioGenerator().vehicleLengthMeters,
  ) {
    val start = System.nanoTime()
    val expected = transaction { ScenarioStartingConfigurationTable.selectAll().count() }
    log(start, "$expected scenarios")

    val dir = File(outputDir).apply { mkdirs() }
    val featureFile = File(dir, FEATURE_FILE)
    val partial = File(dir, "$FEATURE_FILE.partial")
    var written = 0L
    val calculator = FeatureCalculator(ttcNotClosingSeconds, vehicleLengthMeters)

    BufferedWriter(
            OutputStreamWriter(GZIPOutputStream(partial.outputStream()), StandardCharsets.UTF_8))
        .use { out ->
          out.write((keyColumns + featureGroups.values.flatten()).joinToString(","))
          out.newLine()
          var lastId = 0
          while (true) {
            val page = loadPage(lastId)
            if (page.isEmpty()) break
            for (row in page) {
              out.write(calculator.line(row))
              out.newLine()
            }
            lastId = page.last()[ScenarioStartingConfigurationTable.id].value
            val before = written
            written += page.size
            if (written / LOG_EVERY_ROWS != before / LOG_EVERY_ROWS) log(start, "$written rows")
          }
        }
    check(written == expected) { "Wrote $written rows, but the table has $expected scenarios" }
    if (featureFile.exists()) featureFile.delete()
    check(partial.renameTo(featureFile)) { "Could not rename $partial to $featureFile" }

    val info =
        StartScenarioFeatureInfo(
            generatedAt = Instant.now().toString(),
            rowCount = written,
            featureFile = FEATURE_FILE,
            keyColumns = keyColumns,
            featureGroups = featureGroups,
            vehicleLengthMeters = vehicleLengthMeters,
            ttcNotClosingSeconds = ttcNotClosingSeconds,
        )
    File(dir, INFO_FILE)
        .writeText(json.encodeToString(StartScenarioFeatureInfo.serializer(), info) + "\n")
    log(start, "wrote $written rows to ${featureFile.absolutePath}")
  }

  /** The next [PAGE_SIZE] scenarios after [lastId], by id (keyset paging, no server cursor). */
  private fun loadPage(lastId: Int): List<ResultRow> = transaction {
    val sc = ScenarioStartingConfigurationTable
    sc.selectAll()
        .where { sc.id greater lastId }
        .orderBy(sc.id, SortOrder.ASC)
        .limit(PAGE_SIZE)
        .toList()
  }

  /**
   * Turns one row of [ScenarioStartingConfigurationTable] into one CSV line.
   *
   * @property ttcNotClosingSeconds TTC written for a present vehicle that is not closing in.
   * @property vehicleLengthMeters Vehicle length for the bumper gaps.
   */
  internal class FeatureCalculator(
      private val ttcNotClosingSeconds: Double,
      private val vehicleLengthMeters: Double,
  ) {
    private val sc = ScenarioStartingConfigurationTable

    /**
     * A vehicle of a cell.
     *
     * @property positionMeters Front-bumper position (m).
     * @property speedMps Speed (m/s).
     */
    internal data class Car(val positionMeters: Double, val speedMps: Double)

    /**
     * The `relative-kinematics` and `relative-time-gaps` values of one scenario.
     *
     * @param cars The vehicle of each grid cell (index [cellIndex]), `null` for an empty cell.
     * @param egoLane The ego's lane; the ego sits in the middle row.
     * @return The values by column name; `null` is an empty field.
     */
    internal fun relativeFeatures(cars: List<Car?>, egoLane: Int): Map<String, Any?> {
      val ego = checkNotNull(cars[cellIndex(MIDDLE_ROW, egoLane)])
      val values = mutableMapOf<String, Any?>()
      for (slot in slots) {
        val v = slotValues(slot, egoLane, ego, cars)
        values["${slot.name}_present"] = v.present
        values["${slot.name}_speed_diff_mps"] = v.speedDiff
        values["${slot.name}_gap_m"] = v.gap
        values["${slot.name}_ttc_s"] = v.ttc
        values["${slot.name}_tg_s"] = v.tg
      }
      return values
    }

    fun line(row: ResultRow): String {
      val cars =
          sc.cells.map { cell ->
            val position = row[cell.positionMeters]
            val speed = row[cell.speedKmh]
            if (row[cell.type] == null || position == null || speed == null) null
            else Car(position.toDouble(), speed / KMH_PER_MPS)
          }
      val egoLane =
          (RIGHT_LANE..LEFT_LANE).single { lane ->
            row[sc.cells[cellIndex(MIDDLE_ROW, lane)].type] == GridVehicleType.EGO
          }
      val ego = checkNotNull(cars[cellIndex(MIDDLE_ROW, egoLane)])

      val fields = ArrayList<Any?>()
      fields += row[sc.id].value
      fields += row[sc.enumerationIndex]
      fields += row[sc.positionDrawIndex]

      fields += egoLane
      fields += ego.speedMps
      fields += LEFT_LANE - egoLane
      fields += egoLane - RIGHT_LANE

      val relative = relativeFeatures(cars, egoLane)
      for (group in listOf("relative-kinematics", "relative-time-gaps")) {
        featureGroups.getValue(group).forEach { fields += relative.getValue(it) }
      }

      for (row2 in BOTTOM_ROW..TOP_ROW) {
        for (lane in RIGHT_LANE..LEFT_LANE) {
          val isEgo = row2 == MIDDLE_ROW && lane == egoLane
          fields += if (isEgo) null else row[sc.cells[cellIndex(row2, lane)].speedKmh]
        }
      }
      return fields.joinToString(",") { it?.toString().orEmpty() }
    }

    /** Values of one slot; every field is `null` (empty) where the slot's lane does not exist. */
    private data class SlotValues(
        val present: Int? = null,
        val speedDiff: Double? = null,
        val gap: Double? = null,
        val ttc: Double? = null,
        val tg: Double? = null,
    )

    private fun slotValues(slot: Slot, egoLane: Int, ego: Car, cars: List<Car?>): SlotValues {
      val lane = egoLane + slot.offset
      if (lane !in RIGHT_LANE..LEFT_LANE) return SlotValues()
      val car = cars[cellIndex(slot.row, lane)] ?: return SlotValues(present = 0)
      val speedDiff = car.speedMps - ego.speedMps
      val offset = car.positionMeters - ego.positionMeters
      // Beside: bumper clearance, 0 when the boxes overlap; ahead or behind by the offset's sign.
      val besideClearance = maxOf(abs(offset) - vehicleLengthMeters, 0.0)
      return when {
        slot.row == TOP_ROW -> ahead(speedDiff, offset - vehicleLengthMeters, car, ego)
        slot.row == BOTTOM_ROW -> behind(speedDiff, -offset - vehicleLengthMeters, car, ego)
        offset >= 0.0 -> ahead(speedDiff, besideClearance, car, ego).copy(gap = offset)
        else -> behind(speedDiff, besideClearance, car, ego).copy(gap = offset)
      }
    }

    /** A present vehicle ahead of the ego, [gap] metres between the bumpers. */
    private fun ahead(speedDiff: Double, gap: Double, car: Car, ego: Car) =
        SlotValues(
            present = 1,
            speedDiff = speedDiff,
            gap = gap,
            ttc =
                SurroundingTimes.ttcAhead(gap, car.speedMps, ego.speedMps) ?: ttcNotClosingSeconds,
            tg = SurroundingTimes.tgEgo(gap, ego.speedMps),
        )

    /** A present vehicle behind the ego, [gap] metres between the bumpers. */
    private fun behind(speedDiff: Double, gap: Double, car: Car, ego: Car) =
        SlotValues(
            present = 1,
            speedDiff = speedDiff,
            gap = gap,
            ttc =
                SurroundingTimes.ttcBehind(gap, car.speedMps, ego.speedMps) ?: ttcNotClosingSeconds,
            tg = SurroundingTimes.tgNeighbor(gap, car.speedMps),
        )
  }

  private fun log(startNanos: Long, message: String) =
      println("[%7.1f s] %s".format((System.nanoTime() - startNanos) / 1e9, message))
}
