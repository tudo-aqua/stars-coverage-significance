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

package tools.aqua.stars.data.sumo.dataclasses.dynamicData

import tools.aqua.stars.core.types.EntityType
import tools.aqua.stars.data.sumo.dataclasses.staticData.Edge
import tools.aqua.stars.data.sumo.dataclasses.staticData.Lane

/**
 * A vehicle entity in STARS terms.
 *
 * @property vehicleId SUMO vehicle id.
 * @property vehicleType Reference to inferred/known vehicle type.
 * @property currentLane Lane pointer the vehicle is on.
 * @property currentEdge Edge pointer the vehicle is on.
 * @property positionOnLaneMeters Position on lane (m). (SUMO lane position is the front bumper.)
 * @property speedMetersPerSecond Speed (m/s).
 * @property accelerationMetersPerSecondSquared Acceleration (m/s²).
 * @property frontBumperPositionOnLaneMeters Front bumper lane position (m).
 * @property backBumperPositionOnLaneMeters Back bumper lane position (m).
 * @property decelMetersPerSecondSquared vType decel (m/s²).
 * @property emergencyDecelMetersPerSecondSquared vType emergencyDecel (m/s²).
 * @property signals SUMO signal bits (`Vehicle.getSignals`); see [SIGNAL_BLINKER_RIGHT] and
 *   [SIGNAL_BLINKER_LEFT]. SUMO's lane-change model sets a blinker while the vehicle wants to
 *   change lanes, also while the change is blocked.
 */
data class Vehicle(
    val vehicleId: String,
    val vehicleType: VehicleType,
    val currentLane: Lane,
    val currentEdge: Edge,
    val positionOnLaneMeters: Float,
    val speedMetersPerSecond: Float,
    val accelerationMetersPerSecondSquared: Float,
    val frontBumperPositionOnLaneMeters: Float,
    val backBumperPositionOnLaneMeters: Float,
    val decelMetersPerSecondSquared: Float = -4.5f,
    val emergencyDecelMetersPerSecondSquared: Float = -9.0f,
    val signals: Int = 0,
) : EntityType<Vehicle, TimeStep, TickUnitMilliseconds, TickDifferenceMilliseconds>() {

  /** Speed in km/h. */
  val speedKmPerHour: Float = speedMetersPerSecond * 3.6f

  /** Tracks vehicles across ticks by id only. */
  override fun equals(other: Any?): Boolean = other is Vehicle && other.vehicleId == this.vehicleId

  /** Tracks vehicles across ticks by id only. */
  override fun hashCode(): Int = vehicleId.hashCode()

  /**
   * Whether the blinker points in [direction].
   *
   * @param direction Lane-index direction: positive is left, negative is right (SUMO counts lanes
   *   from the right).
   * @return `true` if the blinker of that side is on; `false` for direction 0.
   */
  fun signalsToward(direction: Int): Boolean =
      when {
        direction > 0 -> signals and SIGNAL_BLINKER_LEFT != 0
        direction < 0 -> signals and SIGNAL_BLINKER_RIGHT != 0
        else -> false
      }

  /** SUMO's signal bits. */
  companion object {
    /** `VEH_SIGNAL_BLINKER_RIGHT`. */
    const val SIGNAL_BLINKER_RIGHT: Int = 1

    /** `VEH_SIGNAL_BLINKER_LEFT`. */
    const val SIGNAL_BLINKER_LEFT: Int = 2
  }
}
