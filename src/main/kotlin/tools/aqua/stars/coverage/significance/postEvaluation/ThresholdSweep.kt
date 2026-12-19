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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.transactions.transaction
import tools.aqua.stars.coverage.significance.AI_PILOT_CLASS_NAME
import tools.aqua.stars.coverage.significance.db.tables.MutantsTable
import tools.aqua.stars.coverage.significance.db.tables.ScenarioMutantOutcomesTable

/**
 * One `min*` column of [ScenarioMutantOutcomesTable] used as an oracle input.
 *
 * Every oracle has two sides, ORed: `front` and `rear` for `ttc` and `tg`; for `lc` (lane change)
 * `target` (time gap to the target lane, s) and `far` (clearance to the lane beyond it, m).
 *
 * @property oracle `ttc`, `tg` or `lc`.
 * @property side `front` or `rear`; `target` or `far` for `lc`.
 * @property mode `always`; `after_lane_change` (only ticks shortly after an ego lane change) for a
 *   rear side; `signalled` (only far-lane vehicles signalling toward the target lane) for `lc/far`.
 * @property column The column holding the run's smallest value.
 */
enum class OracleMeasure(
    val oracle: String,
    val side: String,
    val mode: String,
    val column: Column<Float?>,
) {
  /** TTC to the vehicle in front. */
  TTC_FRONT(TTC, FRONT, ALWAYS, ScenarioMutantOutcomesTable.minFrontTtc),
  /** TTC of the vehicle behind, all ticks. */
  TTC_REAR(TTC, REAR, ALWAYS, ScenarioMutantOutcomesTable.minRearTtc),
  /** TTC of the vehicle behind, only after an ego lane change. */
  TTC_REAR_AFTER_LC(TTC, REAR, AFTER_LANE_CHANGE, ScenarioMutantOutcomesTable.minRearTtcAfterLc),
  /** Time gap to the vehicle in front. */
  TG_FRONT(TG, FRONT, ALWAYS, ScenarioMutantOutcomesTable.minFrontTg),
  /** Time gap of the vehicle behind, all ticks. */
  TG_REAR(TG, REAR, ALWAYS, ScenarioMutantOutcomesTable.minRearTg),
  /** Time gap of the vehicle behind, only after an ego lane change. */
  TG_REAR_AFTER_LC(TG, REAR, AFTER_LANE_CHANGE, ScenarioMutantOutcomesTable.minRearTgAfterLc),
  /** Time gap to the target lane at an ego lane change. */
  LC_TARGET_TG(LC, TARGET, ALWAYS, ScenarioMutantOutcomesTable.minLcTargetTg),
  /** Clearance to the far lane at an ego lane change, every vehicle there. */
  LC_FAR_GAP(LC, FAR, ALWAYS, ScenarioMutantOutcomesTable.minLcFarGap),
  /**
   * Clearance to the far lane at an ego lane change, only vehicles signalling toward the target.
   */
  LC_FAR_SIGNAL_GAP(LC, FAR, SIGNALLED, ScenarioMutantOutcomesTable.minLcFarSignalGap);

  /** Key of this measure in `chosen.json`: `oracle/side/mode`. */
  val key: String
    get() = "$oracle/$side/$mode"
}

private const val TTC = "ttc"
private const val TG = "tg"
private const val LC = "lc"
private const val FRONT = "front"
private const val REAR = "rear"
private const val TARGET = "target"
private const val FAR = "far"
private const val ALWAYS = "always"
private const val AFTER_LANE_CHANGE = "after_lane_change"
private const val SIGNALLED = "signalled"

/**
 * The baseline's outcomes, one entry per scenario index. Missing values are +infinity (never a
 * violation).
 *
 * @property scenarioCount Number of starting scenarios.
 * @property accident Whether the baseline had an accident, per scenario.
 * @property laneChanged Whether the baseline changed lanes, per scenario.
 * @property values Baseline minimum per [OracleMeasure], per scenario.
 */
@Suppress("UseDataClass") // A data class would compare the arrays by reference in equals().
class BaselineOutcomes(
    val scenarioCount: Int,
    val accident: BooleanArray,
    val laneChanged: BooleanArray,
    val values: Map<OracleMeasure, FloatArray>,
)

/**
 * One oracle setting of the sweep: "any of [thresholds] violated" (`min < threshold`, combined with
 * OR), or G0 when [thresholds] is empty.
 *
 * @property oracle `g0`, `ttc`, `tg` or `lc`.
 * @property side A side of [OracleMeasure], both sides joined with `+`, or empty.
 * @property mode Mode of the measure, the rear mode of a combined row, or empty.
 * @property label Threshold(s) as written to `sweep.csv`.
 * @property thresholds The measures and their thresholds.
 */
data class OracleSetting(
    val oracle: String,
    val side: String,
    val mode: String,
    val label: String,
    val thresholds: List<Pair<OracleMeasure, Float>>,
) {
  /** Whether this is the accident oracle. */
  val isG0: Boolean
    get() = thresholds.isEmpty()
}

/**
 * Pool and kill numbers of one oracle setting.
 *
 * @property baselineViolations Scenarios the baseline violates; removed from the pool (D9).
 * @property baselineViolationsWithLaneChange Of those, scenarios in which the baseline changed
 *   lanes.
 * @property poolLoss Share of scenarios removed.
 * @property pool Scenarios left in the pool.
 * @property killableMutants Mutants killed in at least one pool scenario.
 * @property mutantsKilledInOver90Pct Mutants killed in more than 90% of the pool.
 * @property killPairs Killing (scenario, mutant) pairs.
 * @property jaccardWithG0 Jaccard overlap of the kill pairs with the G0 kill pairs.
 */
data class SweepStats(
    val baselineViolations: Int,
    val baselineViolationsWithLaneChange: Int,
    val poolLoss: Double,
    val pool: Int,
    val killableMutants: Int,
    val mutantsKilledInOver90Pct: Int,
    val killPairs: Long,
    val jaccardWithG0: Double,
)

/**
 * One line of `sweep.csv`.
 *
 * @property setting The oracle setting.
 * @property stats The numbers.
 */
data class SweepRow(val setting: OracleSetting, val stats: SweepStats)

/**
 * Chosen thresholds of the two sides of one oracle and rear mode, combined with OR. For `lc`,
 * "front" is the target side and "rear" the far side (see [OracleMeasure]).
 *
 * @property oracle `ttc`, `tg` or `lc`.
 * @property rearMode Mode of the second side: `always`, `after_lane_change` or `signalled`.
 * @property front Threshold of the first side (s).
 * @property rear Threshold of the second side (s; m for `lc`).
 * @property combinedPoolLoss Share of scenarios removed by both together.
 * @property withinLimit Whether [combinedPoolLoss] stays within the limit.
 */
@Serializable
data class CombinedChoice(
    val oracle: String,
    val rearMode: String,
    val front: Float,
    val rear: Float,
    val combinedPoolLoss: Double,
    val withinLimit: Boolean,
)

/**
 * Contents of `chosen.json`.
 *
 * @property maxPoolLoss The pool-loss limit used.
 * @property grid Thresholds tried per oracle, or per `oracle/side` where a side has its own unit.
 * @property perSide Chosen threshold per `oracle/side/mode`, or `null` if none stays within the
 *   limit.
 * @property combined Front and rear choices combined.
 * @property seconds Wall-clock time per stage.
 */
@Serializable
data class ChosenThresholds(
    val maxPoolLoss: Double,
    val grid: Map<String, List<Float>>,
    val perSide: Map<String, Float?>,
    val combined: List<CombinedChoice>,
    val seconds: Map<String, Double>,
)

/**
 * Counts kills of every [OracleSetting] over a stream of mutant outcome rows, without keeping the
 * rows. A kill is a mutant violation in a scenario the baseline does not violate (D9).
 *
 * @param baseline The baseline's outcomes.
 * @param settings The settings to count.
 * @param mutantCount Number of mutants; rows carry a mutant index below it.
 */
class SweepAccumulator(
    private val baseline: BaselineOutcomes,
    private val settings: List<OracleSetting>,
    private val mutantCount: Int,
) {
  private val n = baseline.scenarioCount
  private val baseViolations: List<BooleanArray> = settings.map { baselineViolations(it) }
  private val measureIndex: List<IntArray> =
      settings.map { s -> IntArray(s.thresholds.size) { s.thresholds[it].first.ordinal } }
  private val thresholdValues: List<FloatArray> =
      settings.map { s -> FloatArray(s.thresholds.size) { s.thresholds[it].second } }
  private val kills = IntArray(settings.size * mutantCount)
  private val intersection = LongArray(settings.size)
  private val union = LongArray(settings.size)

  /** Rows accepted so far. */
  var rows: Long = 0L
    private set

  /**
   * Adds one (scenario, mutant) outcome.
   *
   * @param scenario Scenario index (`0 until scenarioCount`).
   * @param mutant Mutant index (`0 until mutantCount`).
   * @param accident Whether the mutant had an accident.
   * @param values The mutant's minimum per [OracleMeasure], indexed by ordinal; +infinity if none.
   */
  fun accept(scenario: Int, mutant: Int, accident: Boolean, values: FloatArray) {
    rows++
    val g0 = accident && !baseline.accident[scenario]
    for (k in settings.indices) {
      val killed =
          if (settings[k].isG0) g0
          else !baseViolations[k][scenario] && violates(values, measureIndex[k], thresholdValues[k])
      if (killed) kills[k * mutantCount + mutant]++
      if (killed && g0) intersection[k]++
      if (killed || g0) union[k]++
    }
  }

  /** The numbers of every setting, in the order of the settings. */
  fun stats(): List<SweepStats> =
      settings.indices.map { k ->
        val violations = baseViolations[k].count { it }
        val withLaneChange = (0 until n).count { baseViolations[k][it] && baseline.laneChanged[it] }
        val pool = n - violations
        var killPairs = 0L
        var killable = 0
        var over90 = 0
        for (m in 0 until mutantCount) {
          val c = kills[k * mutantCount + m]
          killPairs += c
          if (c > 0) killable++
          if (c > OVER_KILL_SHARE * pool) over90++
        }
        SweepStats(
            baselineViolations = violations,
            baselineViolationsWithLaneChange = withLaneChange,
            poolLoss = violations.toDouble() / n,
            pool = pool,
            killableMutants = killable,
            mutantsKilledInOver90Pct = over90,
            killPairs = killPairs,
            jaccardWithG0 = if (union[k] > 0) intersection[k].toDouble() / union[k] else Double.NaN,
        )
      }

  private fun baselineViolations(setting: OracleSetting): BooleanArray =
      if (setting.isG0) baseline.accident.copyOf()
      else {
        val cols = setting.thresholds.map { (m, t) -> baseline.values.getValue(m) to t }
        BooleanArray(n) { s -> cols.any { (col, t) -> col[s] < t } }
      }

  private fun violates(values: FloatArray, measures: IntArray, thresholds: FloatArray): Boolean {
    for (i in measures.indices) if (values[measures[i]] < thresholds[i]) return true
    return false
  }

  private companion object {
    const val OVER_KILL_SHARE = 0.9
  }
}

/**
 * Step A.2a of `docs/test-bed-plan.md`: threshold sweep for the TTC, TG and LC oracles (P5, P6,
 * D28).
 *
 * For every [OracleMeasure] and every threshold of [GRID], counts the scenarios the baseline
 * violates (`min < threshold`). Per measure, the largest threshold whose share of such scenarios is
 * at most `maxPoolLoss` is chosen; only the baseline enters this choice. The chosen front and rear
 * thresholds are then combined (front OR rear) and their joint pool loss is reported, which can
 * exceed the limit. Mutant numbers are descriptive only. AiPilot is left out of them.
 *
 * The table is read twice and never held in memory: first the baseline rows, which fix the pool and
 * the thresholds, then every mutant row, streamed into a [SweepAccumulator].
 */
object ThresholdSweep {

  /**
   * Thresholds tried per oracle (s), or per `oracle/side` where that side has its own grid. The far
   * side of `lc` is a clearance in metres: the supervisor's corridor vetoes far-lane vehicles up to
   * 10 m behind and 15 m ahead in bumper clearance.
   */
  val GRID: Map<String, List<Float>> =
      mapOf(
          TTC to listOf(1.0f, 1.5f, 2.0f, 2.5f, 3.0f, 4.0f),
          TG to listOf(0.5f, 0.7f, 0.8f, 0.9f, 1.0f, 1.2f, 1.5f),
          "$LC/$TARGET" to listOf(0.5f, 0.7f, 0.8f, 0.9f, 1.0f, 1.2f, 1.5f),
          "$LC/$FAR" to listOf(1.0f, 2.0f, 5.0f, 10.0f, 15.0f, 20.0f, 30.0f),
      )

  /** Default pool-loss limit (P5). */
  const val DEFAULT_MAX_POOL_LOSS: Double = 0.05

  /** Where `sweep.csv` and `chosen.json` are written. */
  const val OUTPUT_DIR: String = "postEvaluation/threshold_sweep"

  private const val CHUNK_SCENARIOS = 2048
  private const val FETCH_SIZE = 50_000
  private val json = Json { prettyPrint = true }

  /** Front measure and rear measures of each oracle, for the combined rows. */
  private val COMBINATIONS: List<Pair<OracleMeasure, List<OracleMeasure>>> =
      listOf(
          OracleMeasure.TTC_FRONT to
              listOf(OracleMeasure.TTC_REAR, OracleMeasure.TTC_REAR_AFTER_LC),
          OracleMeasure.TG_FRONT to listOf(OracleMeasure.TG_REAR, OracleMeasure.TG_REAR_AFTER_LC),
          OracleMeasure.LC_TARGET_TG to
              listOf(OracleMeasure.LC_FAR_GAP, OracleMeasure.LC_FAR_SIGNAL_GAP),
      )

  /** The grid of [measure]. */
  private fun gridOf(measure: OracleMeasure): List<Float> =
      GRID["${measure.oracle}/${measure.side}"] ?: GRID.getValue(measure.oracle)

  /**
   * Loads the table, runs the sweep, prints it and writes the outputs to [OUTPUT_DIR].
   *
   * @param maxPoolLoss Largest share of scenarios the baseline may violate.
   */
  fun run(maxPoolLoss: Double = DEFAULT_MAX_POOL_LOSS) {
    val t0 = System.nanoTime()
    val controllers = loadControllers()
    val (scenarioIds, baseline) = loadBaseline(controllers.baselineId)
    val t1 = System.nanoTime()
    println(
        "${baseline.scenarioCount} scenarios with a baseline row, " +
            "${controllers.mutantRow.size} mutants (AiPilot excluded); baseline loaded in " +
            "%.1f s".format((t1 - t0) / 1e9))

    val (settings, chosen) = chooseSettings(baseline, maxPoolLoss)
    val accumulator = SweepAccumulator(baseline, settings, controllers.mutantRow.size)
    streamMutants(scenarioIds, controllers, accumulator)
    val t2 = System.nanoTime()
    val expected = controllers.mutantRow.size.toLong() * baseline.scenarioCount
    if (accumulator.rows != expected) {
      // Missing rows count as "no violation"; say so instead of hiding it.
      println("WARNING: ${expected - accumulator.rows} missing (scenario, mutant) pairs")
    }

    val rows = settings.zip(accumulator.stats()) { s, st -> SweepRow(s, st) }
    val dir = File(OUTPUT_DIR).apply { mkdirs() }
    val csv = toCsv(rows)
    File(dir, "sweep.csv").writeText(csv)
    val seconds = mapOf("baseline" to (t1 - t0) / 1e9, "mutants" to (t2 - t1) / 1e9)
    val chosenJson =
        json.encodeToString(ChosenThresholds.serializer(), chosen.copy(seconds = seconds))
    File(dir, "chosen.json").writeText(chosenJson)
    print(csv)
    println(chosenJson)
    println("Wrote $dir/sweep.csv and chosen.json")
  }

  /**
   * Runs the sweep on in-memory data; [feed] passes every mutant row to the accumulator.
   *
   * @return The `sweep.csv` rows and the chosen thresholds (without timings).
   */
  fun sweep(
      baseline: BaselineOutcomes,
      mutantCount: Int,
      maxPoolLoss: Double,
      feed: (SweepAccumulator) -> Unit,
  ): Pair<List<SweepRow>, ChosenThresholds> {
    val (settings, chosen) = chooseSettings(baseline, maxPoolLoss)
    val accumulator = SweepAccumulator(baseline, settings, mutantCount)
    feed(accumulator)
    return settings.zip(accumulator.stats()) { s, st -> SweepRow(s, st) } to chosen
  }

  /**
   * Picks the thresholds from the baseline alone and lists every setting to count: G0, each grid
   * value of each measure, and the combined choices.
   */
  fun chooseSettings(
      baseline: BaselineOutcomes,
      maxPoolLoss: Double,
  ): Pair<List<OracleSetting>, ChosenThresholds> {
    val n = baseline.scenarioCount
    fun poolLoss(thresholds: List<Pair<OracleMeasure, Float>>): Double {
      val cols = thresholds.map { (m, t) -> baseline.values.getValue(m) to t }
      return (0 until n).count { s -> cols.any { (col, t) -> col[s] < t } }.toDouble() / n
    }

    val settings = mutableListOf(OracleSetting("g0", "", "", "", emptyList()))
    val chosen = mutableMapOf<OracleMeasure, Float?>()
    for (measure in OracleMeasure.entries) {
      val grid = gridOf(measure)
      var best: Float? = null
      for (threshold in grid) {
        val thresholds = listOf(measure to threshold)
        settings +=
            OracleSetting(
                measure.oracle, measure.side, measure.mode, threshold.toString(), thresholds)
        if (poolLoss(thresholds) <= maxPoolLoss) best = threshold
      }
      if (best == grid.last()) {
        println(
            "WARNING: ${measure.key} is at the top of the grid; the pool-loss limit does not " +
                "bound it")
      }
      chosen[measure] = best
    }

    val combined = mutableListOf<CombinedChoice>()
    for ((front, rears) in COMBINATIONS) {
      for (rear in rears) {
        val f = chosen[front]
        val r = chosen[rear]
        if (f == null || r == null) {
          println(
              "WARNING: no ${front.oracle} threshold within the limit (front $f, rear/${rear.mode} $r)")
          continue
        }
        val thresholds = listOf(front to f, rear to r)
        val loss = poolLoss(thresholds)
        settings +=
            OracleSetting(
                front.oracle, "${front.side}+${rear.side}", rear.mode, "$f/$r", thresholds)
        combined += CombinedChoice(front.oracle, rear.mode, f, r, loss, loss <= maxPoolLoss)
      }
    }

    val perSide = chosen.entries.associate { (m, t) -> m.key to t }
    return settings to ChosenThresholds(maxPoolLoss, GRID, perSide, combined, emptyMap())
  }

  /**
   * Ids of the baseline and of the mutants.
   *
   * @property baselineId Id of the baseline in [MutantsTable].
   * @property mutantRow Mutant index per id in [MutantsTable] (baseline and AiPilot excluded).
   */
  private class Controllers(val baselineId: Int, val mutantRow: Map<Int, Int>)

  private fun loadControllers(): Controllers = transaction {
    val controllers =
        MutantsTable.select(MutantsTable.id, MutantsTable.mutantNumber, MutantsTable.className)
            .map {
              Triple(
                  it[MutantsTable.id].value,
                  it[MutantsTable.mutantNumber],
                  it[MutantsTable.className])
            }
    val baselineId = controllers.single { it.second == -1 }.first
    val mutantRow =
        controllers
            .filter { it.second != -1 && it.third != AI_PILOT_CLASS_NAME }
            .map { it.first }
            .sorted()
            .withIndex()
            .associate { (row, id) -> id to row }
    Controllers(baselineId, mutantRow)
  }

  /**
   * Reads the baseline rows. The scenarios are those with a baseline row, so that a partly
   * evaluated scenario set does not count its unevaluated scenarios as violation-free.
   *
   * @return The sorted scenario ids and the baseline outcomes, indexed alike.
   */
  private fun loadBaseline(baselineId: Int): Pair<IntArray, BaselineOutcomes> = transaction {
    val t = ScenarioMutantOutcomesTable
    val rows =
        t.select(listOf(t.scenarioConfigId, t.accidentAny, t.nLaneChanges) + measureColumns())
            .where { t.mutantId eq baselineId }
            .fetchSize(FETCH_SIZE)
            .map { r ->
              Triple(
                  r[t.scenarioConfigId],
                  r[t.accidentAny] to (r[t.nLaneChanges] > 0),
                  FloatArray(OracleMeasure.entries.size) {
                    r[OracleMeasure.entries[it].column] ?: Float.POSITIVE_INFINITY
                  })
            }
            .sortedBy { it.first }
    val n = rows.size
    val ids = IntArray(n) { rows[it].first }
    val values =
        OracleMeasure.entries.associateWith { m -> FloatArray(n) { rows[it].third[m.ordinal] } }
    ids to
        BaselineOutcomes(
            scenarioCount = n,
            accident = BooleanArray(n) { rows[it].second.first },
            laneChanged = BooleanArray(n) { rows[it].second.second },
            values = values)
  }

  /** Streams the mutant rows of the baseline's scenarios, in chunks of scenario ids. */
  private fun streamMutants(
      scenarioIds: IntArray,
      controllers: Controllers,
      accumulator: SweepAccumulator,
  ) {
    val t = ScenarioMutantOutcomesTable
    val columns = listOf(t.scenarioConfigId, t.mutantId, t.accidentAny) + measureColumns()
    val values = FloatArray(OracleMeasure.entries.size)
    var chunks = 0
    val chunkList = scenarioIds.asList().chunked(CHUNK_SCENARIOS)
    for (chunk in chunkList) {
      transaction {
        t.select(columns)
            .where {
              t.scenarioConfigId.between(chunk.first(), chunk.last()) and
                  (t.mutantId neq controllers.baselineId)
            }
            .fetchSize(FETCH_SIZE)
            .forEach { r ->
              val s = scenarioIds.binarySearch(r[t.scenarioConfigId])
              val row = controllers.mutantRow[r[t.mutantId]] ?: return@forEach // AiPilot
              if (s < 0) return@forEach // no baseline row for this scenario
              for (m in OracleMeasure.entries) {
                values[m.ordinal] = r[m.column] ?: Float.POSITIVE_INFINITY
              }
              accumulator.accept(s, row, r[t.accidentAny], values)
            }
      }
      if (++chunks % PROGRESS_EVERY_CHUNKS == 0) {
        println("  $chunks / ${chunkList.size} chunks, ${accumulator.rows} mutant rows")
      }
    }
  }

  private const val PROGRESS_EVERY_CHUNKS = 50

  private fun measureColumns(): List<Column<Float?>> = OracleMeasure.entries.map { it.column }

  private fun toCsv(rows: List<SweepRow>): String = buildString {
    appendLine(
        "oracle,side,mode,threshold,baseline_violations,baseline_violations_with_lane_change," +
            "pool_loss,pool,killable_mutants,mutants_killed_in_over_90pct,kill_pairs,jaccard_with_g0")
    for (r in rows) {
      val s = r.stats
      appendLine(
          listOf(
                  r.setting.oracle,
                  r.setting.side,
                  r.setting.mode,
                  r.setting.label,
                  s.baselineViolations,
                  s.baselineViolationsWithLaneChange,
                  s.poolLoss,
                  s.pool,
                  s.killableMutants,
                  s.mutantsKilledInOver90Pct,
                  s.killPairs,
                  s.jaccardWithG0)
              .joinToString(","))
    }
  }
}
