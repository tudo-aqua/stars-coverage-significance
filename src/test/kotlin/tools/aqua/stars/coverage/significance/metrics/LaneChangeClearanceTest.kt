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

package tools.aqua.stars.coverage.significance.metrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import tools.aqua.stars.coverage.validation.predicates.PredicateTestHelper.getTestTimeStep
import tools.aqua.stars.coverage.validation.predicates.PredicateTestHelper.getTestVehicle
import tools.aqua.stars.coverage.validation.predicates.PredicateTestHelper.roadNetwork
import tools.aqua.stars.coverage.validation.predicates.leftLane
import tools.aqua.stars.coverage.validation.predicates.middleLane
import tools.aqua.stars.coverage.validation.predicates.rightLane
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.Vehicle
import tools.aqua.stars.data.sumo.dataclasses.staticData.Lane

/**
 * Tests for [LaneChangeClearance] and the lane-change values of [ScenarioMutantOutcomeMetric] on
 * hand-built ticks. Test vehicles are 2 m long; lane indices are 0 (right) to 2 (left).
 */
class LaneChangeClearanceTest {

  private fun car(
      id: String,
      lane: Lane,
      front: Float,
      kmh: Float = 90f,
      signals: Int = 0,
  ): Vehicle = getTestVehicle(id, lane, front, kmh).copy(signals = signals)

  /** Overlapping boxes have clearance and time gap 0; otherwise bumper to bumper. */
  @Test
  fun `clearance is zero for an overlap and bumper to bumper otherwise`() {
    val ego = car("ego", roadNetwork.leftLane, 100f, kmh = 36f)
    assertEquals(0.0, LaneChangeClearance.clearance(ego, car("b", roadNetwork.rightLane, 101f)))
    assertEquals(0.0, LaneChangeClearance.timeGap(ego, car("b", roadNetwork.rightLane, 101f)))
    // Other car's back bumper at 108, ego's front at 100; the ego (10 m/s) is the rear vehicle.
    val ahead = car("b", roadNetwork.rightLane, 110f)
    assertEquals(8.0, LaneChangeClearance.clearance(ego, ahead), 1e-6)
    assertEquals(0.8, LaneChangeClearance.timeGap(ego, ahead)!!, 1e-6)
  }

  /** The accident pattern: a car beside the ego on the far lane gives far clearance 0. */
  @Test
  fun `far-lane car beside the ego gives far clearance zero`() {
    val ego = car("ego", roadNetwork.leftLane, 100f)
    val signalling = car("p", roadNetwork.rightLane, 100f, signals = Vehicle.SIGNAL_BLINKER_LEFT)
    val v = LaneChangeClearance.atLaneChange(ego, listOf(signalling), fromLane = 2, toLane = 1)
    assertEquals(0.0, v.farGapMeters)
    assertEquals(0.0, v.farTgSeconds)
    assertEquals(0.0, v.farSignalGapMeters)
    assertNull(v.targetGapMeters)
  }

  /** Only a blinker toward the target lane counts for the signalled value. */
  @Test
  fun `blinker away from the target lane does not count as signalled`() {
    val ego = car("ego", roadNetwork.leftLane, 100f)
    val away = car("p", roadNetwork.rightLane, 100f, signals = Vehicle.SIGNAL_BLINKER_RIGHT)
    val v = LaneChangeClearance.atLaneChange(ego, listOf(away), fromLane = 2, toLane = 1)
    assertEquals(0.0, v.farGapMeters)
    assertNull(v.farSignalGapMeters)
  }

  /** A far-lane car well behind and a target-lane car ahead give their clearances. */
  @Test
  fun `clearances to the far and the target lane`() {
    val ego = car("ego", roadNetwork.rightLane, 100f)
    // Changing left: target lane 1, far lane 2. Far car's front at 38, ego's back at 98.
    val far = car("far", roadNetwork.leftLane, 38f)
    val target = car("target", roadNetwork.middleLane, 132f)
    val v = LaneChangeClearance.atLaneChange(ego, listOf(far, target), fromLane = 0, toLane = 1)
    assertEquals(60.0, v.farGapMeters!!, 1e-6)
    assertEquals(30.0, v.targetGapMeters!!, 1e-6)
    assertEquals(30.0 / 25.0, v.targetTgSeconds!!, 1e-6)
  }

  /** Only cars next to the ego whose blinker points at the ego's lane are cut-ins. */
  @Test
  fun `signalling cut-ins come from both sides`() {
    val ego = car("ego", roadNetwork.middleLane, 100f)
    val fromRight = car("r", roadNetwork.rightLane, 90f, signals = Vehicle.SIGNAL_BLINKER_LEFT)
    val awayRight = car("r2", roadNetwork.rightLane, 90f, signals = Vehicle.SIGNAL_BLINKER_RIGHT)
    val fromLeft = car("l", roadNetwork.leftLane, 120f, signals = Vehicle.SIGNAL_BLINKER_RIGHT)
    val ids =
        LaneChangeClearance.signallingCutIns(ego, listOf(fromRight, awayRight, fromLeft)).map {
          it.vehicleId
        }
    assertEquals(listOf("r", "l"), ids)
  }

  /**
   * The metric puts the values on the tick at which the ego's lane changed, computed from the tick
   * before, and counts the other cars' lane changes next to the ego.
   */
  @Test
  fun `metric records the values at the ego lane change`() {
    val metric = ScenarioMutantOutcomeMetric()
    val signalling = Vehicle.SIGNAL_BLINKER_LEFT
    val tick0 =
        listOf(
            car("ego", roadNetwork.leftLane, 100f),
            car("p", roadNetwork.rightLane, 100f, signals = signalling))
    val tick1 =
        listOf(
            car("ego", roadNetwork.middleLane, 102.5f),
            car("p", roadNetwork.middleLane, 102.5f, signals = signalling))

    val first = metric.evaluate(getTestTimeStep(tick0, tickTimeMillis = 0L))
    val second = metric.evaluate(getTestTimeStep(tick1, tickTimeMillis = 100L))

    assertNull(first.lcFarGap)
    assertEquals(0, first.otherLaneChanges)
    assertEquals(0f, second.lcFarGap)
    assertEquals(0f, second.lcFarSignalGap)
    assertNull(second.lcTargetGap)
    assertEquals(1, second.otherLaneChanges)
    // In tick 0, p is on the far side of the middle lane, not next to the ego: no cut-in.
    assertNull(first.cutInSignalGap)
  }

  /** Without an ego lane change the lane-change values stay null. */
  @Test
  fun `no lane change leaves the values null`() {
    val metric = ScenarioMutantOutcomeMetric()
    val vehicles =
        listOf(car("ego", roadNetwork.leftLane, 100f), car("p", roadNetwork.rightLane, 100f))
    metric.evaluate(getTestTimeStep(vehicles, tickTimeMillis = 0L))
    val v = metric.evaluate(getTestTimeStep(vehicles, tickTimeMillis = 100L))
    assertNull(v.lcFarGap)
    assertNull(v.lcTargetTg)
  }
}
