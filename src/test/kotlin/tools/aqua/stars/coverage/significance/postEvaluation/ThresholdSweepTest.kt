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

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests for [ThresholdSweep] and [SweepAccumulator] on hand-built outcomes, without the database.
 * Two scenarios and one mutant: the baseline violates every measure in scenario 0 (after a lane
 * change), the mutant in scenario 1, where it also has an accident.
 */
class ThresholdSweepTest {

  private val inf = Float.POSITIVE_INFINITY

  private val baseline =
      BaselineOutcomes(
          scenarioCount = 2,
          accident = booleanArrayOf(false, false),
          laneChanged = booleanArrayOf(true, false),
          values = OracleMeasure.entries.associateWith { floatArrayOf(0.5f, inf) },
      )

  private val mutantRows =
      listOf(
          Triple(0, false, FloatArray(OracleMeasure.entries.size) { inf }),
          Triple(1, true, FloatArray(OracleMeasure.entries.size) { 0.5f }),
      )

  private fun evaluate(thresholds: List<Pair<OracleMeasure, Float>>): SweepStats {
    val setting = OracleSetting("t", "", "", "", thresholds)
    val acc = SweepAccumulator(baseline, listOf(setting), mutantCount = 1)
    for ((s, accident, values) in mutantRows) acc.accept(s, 0, accident, values)
    return acc.stats().single()
  }

  /** Scenarios the baseline violates leave the pool; only the remaining ones can kill. */
  @Test
  fun `baseline violations leave the pool and only the rest counts as kills`() {
    val s = evaluate(listOf(OracleMeasure.TTC_FRONT to 1.0f))
    assertEquals(1, s.baselineViolations)
    assertEquals(1, s.baselineViolationsWithLaneChange)
    assertEquals(1, s.pool)
    assertEquals(1, s.killableMutants)
    assertEquals(1L, s.killPairs)
    assertEquals(1.0, s.jaccardWithG0)
  }

  /** A violation needs `min < threshold`, so a value equal to the threshold does not count. */
  @Test
  fun `threshold at the value is not a violation`() {
    val s = evaluate(listOf(OracleMeasure.TTC_FRONT to 0.5f))
    assertEquals(0, s.baselineViolations)
    assertEquals(0L, s.killPairs)
  }

  /** The choice is the largest grid value whose pool loss stays within the limit, or none. */
  @Test
  fun `picks the largest threshold within the pool-loss limit`() {
    // The baseline violates half the scenarios from 0.7 s on, so only 0.5 s stays within 5%.
    val (_, chosen) = ThresholdSweep.chooseSettings(baseline, maxPoolLoss = 0.05)
    assertEquals(0.5f, chosen.perSide["tg/front/always"])
    assertEquals(null, chosen.perSide["ttc/front/always"])
  }

  /** Each combined oracle ORs the chosen front and rear thresholds, once per rear mode. */
  @Test
  fun `combined oracles OR front and rear`() {
    val (settings, chosen) = ThresholdSweep.chooseSettings(baseline, maxPoolLoss = 0.05)
    val combined = settings.filter { it.oracle == "tg" && it.side == "front+rear" }
    assertEquals(listOf("always", "after_lane_change"), combined.map { it.mode })
    assertTrue(combined.all { it.thresholds.size == 2 })
    assertEquals(2, chosen.combined.size)
  }

  /** The streaming counts match a direct evaluation of a random table, for every setting. */
  @Test
  fun `accumulator matches brute force on a random table`() {
    val rnd = Random(7)
    val n = 50
    val mutants = 6
    val measures = OracleMeasure.entries
    fun value(): Float = if (rnd.nextDouble() < 0.3) inf else rnd.nextDouble(0.0, 3.0).toFloat()
    val base =
        BaselineOutcomes(
            scenarioCount = n,
            accident = BooleanArray(n) { rnd.nextDouble() < 0.05 },
            laneChanged = BooleanArray(n) { rnd.nextBoolean() },
            values = measures.associateWith { FloatArray(n) { value() } })
    val accident = Array(mutants) { BooleanArray(n) { rnd.nextDouble() < 0.1 } }
    val values = Array(mutants) { Array(n) { FloatArray(measures.size) { value() } } }

    val (rows, _) =
        ThresholdSweep.sweep(base, mutants, maxPoolLoss = 0.3) { acc ->
          for (m in 0 until mutants) for (s in 0 until n) {
            acc.accept(s, m, accident[m][s], values[m][s])
          }
        }

    for (row in rows) {
      val t = row.setting.thresholds
      val baseViol =
          BooleanArray(n) { s ->
            if (t.isEmpty()) base.accident[s]
            else t.any { (m, th) -> base.values.getValue(m)[s] < th }
          }
      var killPairs = 0L
      var killable = 0
      var inter = 0L
      var union = 0L
      for (m in 0 until mutants) {
        var k = 0
        for (s in 0 until n) {
          val g0 = accident[m][s] && !base.accident[s]
          val kill =
              if (t.isEmpty()) g0
              else !baseViol[s] && t.any { (meas, th) -> values[m][s][meas.ordinal] < th }
          if (kill) k++
          if (kill && g0) inter++
          if (kill || g0) union++
        }
        killPairs += k
        if (k > 0) killable++
      }
      val label =
          "${row.setting.oracle}/${row.setting.side}/${row.setting.mode}/${row.setting.label}"
      assertEquals(baseViol.count { it }, row.stats.baselineViolations, label)
      assertEquals(killPairs, row.stats.killPairs, label)
      assertEquals(killable, row.stats.killableMutants, label)
      val jaccard = if (union > 0) inter.toDouble() / union else Double.NaN
      assertEquals(jaccard, row.stats.jaccardWithG0, label)
    }
  }
}
