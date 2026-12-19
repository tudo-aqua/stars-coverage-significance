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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.LEFT_LANE
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.MIDDLE_ROW
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.RIGHT_LANE
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.cellIndex
import tools.aqua.stars.coverage.significance.postEvaluation.StartScenarioFeatureExport.FeatureCalculator
import tools.aqua.stars.coverage.significance.postEvaluation.StartScenarioFeatureExport.FeatureCalculator.Car

/** Tests for the beside slots of [StartScenarioFeatureExport]. */
class StartScenarioFeatureExportTest {

  private val calculator =
      FeatureCalculator(ttcNotClosingSeconds = 1.0e4, vehicleLengthMeters = 5.0)

  private fun kmh(v: Double) = v / 3.6

  /**
   * The middle row of scenario 835448: ego on the left lane at 100 km/h, a 70 km/h car beside it on
   * lane 1 and a 110 km/h car beside it on lane 0, all at 135 m. Both overlap the ego.
   */
  @Test
  fun `overlapping beside cars have TTC and time gap zero`() {
    val cars = MutableList<Car?>(9) { null }
    cars[cellIndex(MIDDLE_ROW, LEFT_LANE)] = Car(135.0, kmh(100.0))
    cars[cellIndex(MIDDLE_ROW, 1)] = Car(135.0, kmh(70.0))
    cars[cellIndex(MIDDLE_ROW, RIGHT_LANE)] = Car(135.0, kmh(110.0))

    val f = calculator.relativeFeatures(cars, egoLane = LEFT_LANE)

    for (slot in listOf("beside_r1", "beside_r2")) {
      assertEquals(0.0, f["${slot}_ttc_s"], slot)
      assertEquals(0.0, f["${slot}_tg_s"], slot)
      assertEquals(0.0, f["${slot}_gap_m"], slot)
    }
    // No lane left of the ego: the slot is empty, not "no vehicle".
    assertNull(f["beside_l1_present"])
    assertNull(f["beside_l1_tg_s"])
  }

  /** A beside car with a clearance counts as ahead or behind by the sign of its offset. */
  @Test
  fun `beside car with a clearance uses the ahead and behind formulas`() {
    val cars = MutableList<Car?>(9) { null }
    val ego = Car(135.0, kmh(100.0))
    cars[cellIndex(MIDDLE_ROW, LEFT_LANE)] = ego
    cars[cellIndex(MIDDLE_ROW, 1)] = Car(145.0, kmh(70.0)) // 10 m ahead, 5 m clearance
    cars[cellIndex(MIDDLE_ROW, RIGHT_LANE)] = Car(127.0, kmh(70.0)) // 8 m behind, 3 m clearance

    val f = calculator.relativeFeatures(cars, egoLane = LEFT_LANE)

    assertEquals(10.0, f["beside_r1_gap_m"])
    assertEquals(5.0 / ego.speedMps, f["beside_r1_tg_s"] as Double, 1e-9)
    assertEquals(5.0 / (ego.speedMps - kmh(70.0)), f["beside_r1_ttc_s"] as Double, 1e-9)
    assertEquals(-8.0, f["beside_r2_gap_m"])
    assertEquals(3.0 / kmh(70.0), f["beside_r2_tg_s"] as Double, 1e-9)
    // The car behind is slower, so it is not closing in.
    assertEquals(1.0e4, f["beside_r2_ttc_s"])
  }
}
