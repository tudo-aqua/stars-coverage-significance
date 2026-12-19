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

import kotlin.math.max
import kotlin.math.sign
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.Vehicle

/**
 * Lane-change criticality values of [ScenarioMutantOutcomeMetric], computed from the vehicles of
 * one tick without any SUMO call.
 *
 * All distances are longitudinal bumper clearances on the lane position axis, `0` when the two
 * bounding boxes overlap (one vehicle beside the other). A time gap is that clearance divided by
 * the speed of the rear vehicle of the pair, the convention of [SurroundingTimes.tgEgo] and
 * [SurroundingTimes.tgNeighbor]; it is `0` for an overlap and `null` when the rear vehicle stands
 * still. Only vehicles on the ego's edge count.
 */
object LaneChangeClearance {

  /**
   * The values at one ego lane change, taken from the tick before it (the state the decision was
   * made in). `null` where no vehicle is on the lane in question.
   *
   * @property targetGapMeters Smallest clearance to a vehicle on the target lane.
   * @property targetTgSeconds Smallest time gap to a vehicle on the target lane.
   * @property farGapMeters Smallest clearance to a vehicle on the far lane, the lane beyond the
   *   target lane, from which a vehicle reaches the target lane with one lane change.
   * @property farTgSeconds Smallest time gap to a vehicle on the far lane.
   * @property farSignalGapMeters Like [farGapMeters], only vehicles whose blinker points toward the
   *   target lane.
   */
  data class AtLaneChange(
      val targetGapMeters: Double?,
      val targetTgSeconds: Double?,
      val farGapMeters: Double?,
      val farTgSeconds: Double?,
      val farSignalGapMeters: Double?,
  )

  private val Vehicle.lane: Int
    get() = currentLane.laneIndex

  /**
   * Longitudinal bumper clearance between [a] and [b].
   *
   * @param a One vehicle.
   * @param b The other vehicle.
   * @return The clearance (m), `0` when their bounding boxes overlap.
   */
  fun clearance(a: Vehicle, b: Vehicle): Double =
      max(
          0.0,
          max(
                  b.backBumperPositionOnLaneMeters - a.frontBumperPositionOnLaneMeters,
                  a.backBumperPositionOnLaneMeters - b.frontBumperPositionOnLaneMeters,
              )
              .toDouble())

  /**
   * Time gap between [a] and [b]: [clearance] divided by the speed of the rear vehicle.
   *
   * @param a One vehicle.
   * @param b The other vehicle.
   * @return The time gap (s), `0` for an overlap, `null` if the rear vehicle stands still.
   */
  fun timeGap(a: Vehicle, b: Vehicle): Double? {
    val gap = clearance(a, b)
    if (gap == 0.0) return 0.0
    val rear = if (a.frontBumperPositionOnLaneMeters < b.frontBumperPositionOnLaneMeters) a else b
    val speed = rear.speedMetersPerSecond.toDouble()
    return if (speed > 0.0) gap / speed else null
  }

  /**
   * The values of an ego lane change from [fromLane] to [toLane].
   *
   * @param ego The ego in the tick before the lane change.
   * @param others The other vehicles of that tick.
   * @param fromLane Lane index the ego leaves.
   * @param toLane Lane index the ego enters.
   * @return The values; all `null` if the lanes are equal.
   */
  fun atLaneChange(ego: Vehicle, others: List<Vehicle>, fromLane: Int, toLane: Int): AtLaneChange {
    val direction = (toLane - fromLane).sign
    val onEdge = others.filter { it.currentEdge.edgeId == ego.currentEdge.edgeId }
    val target = if (direction == 0) emptyList() else onEdge.filter { it.lane == toLane }
    val far = if (direction == 0) emptyList() else onEdge.filter { it.lane == toLane + direction }
    val farSignalling = far.filter { it.signalsToward(-direction) }
    return AtLaneChange(
        targetGapMeters = target.minOfOrNull { clearance(ego, it) },
        targetTgSeconds = target.mapNotNull { timeGap(ego, it) }.minOrNull(),
        farGapMeters = far.minOfOrNull { clearance(ego, it) },
        farTgSeconds = far.mapNotNull { timeGap(ego, it) }.minOrNull(),
        farSignalGapMeters = farSignalling.minOfOrNull { clearance(ego, it) },
    )
  }

  /**
   * The vehicles on a lane next to the ego whose blinker points toward the ego's lane: a cut-in the
   * vehicle wants to make.
   *
   * @param ego The ego.
   * @param others The other vehicles of the same tick.
   * @return Those vehicles.
   */
  fun signallingCutIns(ego: Vehicle, others: List<Vehicle>): List<Vehicle> =
      others.filter {
        val offset = it.lane - ego.lane
        it.currentEdge.edgeId == ego.currentEdge.edgeId &&
            (offset == 1 || offset == -1) &&
            it.signalsToward(-offset)
      }
}
