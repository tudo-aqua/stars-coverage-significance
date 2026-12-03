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

package tools.aqua.stars.sumo

import org.eclipse.sumo.libsumo.Vehicle as SumoVehicle

/**
 * The ego's own state at the start of a control tick, read once and handed to every stage.
 *
 * There is no second source for the ego's own state, so it is shared rather than perceived twice
 * (`docs/v2-scenarios-and-mutants-plan.md` section 9.3): the input split applies to the other
 * vehicles.
 *
 * @property speedMps Current speed in m/s.
 * @property laneIndex Current lane index (0 is the rightmost lane).
 * @property lanePositionMeters Position of the front bumper along the lane in m.
 * @property roadId Id of the edge the ego is on.
 */
data class EgoState(
    val speedMps: Double,
    val laneIndex: Int,
    val lanePositionMeters: Double,
    val roadId: String,
)

/**
 * What the controller asks the vehicle to do this tick, before the physical limits are applied.
 *
 * @property targetSpeedMps Requested speed in m/s. May be anything, including a value the vehicle
 *   cannot reach this tick or a non-finite one if a fault produced it; [VehicleActuator] is what
 *   makes it executable.
 * @property laneIntent `1` for a change to the left, `-1` to the right, `0` for staying.
 */
data class ControlCommand(
    val targetSpeedMps: Double,
    val laneIntent: Int,
)

/**
 * Applies a [ControlCommand] to the ego in SUMO, enforcing the physical limits of the vehicle and
 * nothing else (hazard H6 of `docs/v2-scenarios-and-mutants-plan.md` section 9.1).
 *
 * This layer is deliberately **not** mutated (D18): it is listed in `mutantkraken.config.json`'s
 * `ignore_files`, so no mutant can command a negative speed, an acceleration no car could produce
 * or a lane that does not exist. Everything that decides *what* to drive lives in [Autopilot] and
 * is fully mutable; this file only decides what is physically possible, so that a mutant's effect
 * is always a driving mistake rather than an impossible command the simulation happens to accept.
 *
 * The limits here are physical, not comfortable: emergency braking and the car's own top speed. The
 * comfort bounds a reasonable controller keeps to are planner parameters in [Autopilot].
 *
 * @property maxAccelerationMps2 Highest acceleration the vehicle can produce.
 * @property maxDecelerationMps2 Highest deceleration the vehicle can produce (emergency braking).
 * @property maxSpeedMps Highest speed the vehicle can reach.
 * @property stepLengthSeconds Simulation step length, over which the limits are applied.
 * @property laneChangeDurationSeconds Duration passed to SUMO's `changeLane`, i.e. how long the
 *   request is kept. An actuation detail, not a decision, hence not a controller parameter.
 */
class VehicleActuator(
    val maxAccelerationMps2: Double = PHYSICAL_MAX_ACCELERATION_MPS2,
    val maxDecelerationMps2: Double = PHYSICAL_MAX_DECELERATION_MPS2,
    val maxSpeedMps: Double = PHYSICAL_MAX_SPEED_MPS,
    val stepLengthSeconds: Double = STEP_LENGTH_SECONDS,
    val laneChangeDurationSeconds: Double = LANE_CHANGE_DURATION_SECONDS,
) {

  /**
   * Reads the ego's own state from SUMO.
   *
   * @param egoId Id of the ego vehicle.
   * @return The ego's state at this tick.
   */
  fun readEgoState(egoId: String): EgoState =
      EgoState(
          speedMps = SumoVehicle.getSpeed(egoId),
          laneIndex = SumoVehicle.getLaneIndex(egoId),
          lanePositionMeters = SumoVehicle.getLanePosition(egoId),
          roadId = SumoVehicle.getRoadID(egoId))

  /**
   * Clamps [command] to the physical limits and sends it to SUMO.
   *
   * @param egoId Id of the ego vehicle.
   * @param egoState The ego's state as read at the start of this tick.
   * @param command What the controller decided.
   * @return The maneuver that was actually executed, which is what the recorded tick data shows.
   */
  fun apply(egoId: String, egoState: EgoState, command: ControlCommand): MutantManeuver {
    val speedMps = clampSpeed(egoState.speedMps, command.targetSpeedMps)
    SumoVehicle.setSpeed(egoId, speedMps)

    val direction = applyLaneIntent(egoId, egoState, command.laneIntent)
    return MutantManeuver(speedMps, direction)
  }

  /**
   * Keeps the commanded speed within one step's acceleration and deceleration and inside `[0,
   * maxSpeedMps]`. A non-finite command is treated as no command at all, i.e. as holding the
   * current speed, since there is no physically meaningful way to execute it.
   */
  private fun clampSpeed(currentSpeedMps: Double, targetSpeedMps: Double): Double {
    val requested = if (targetSpeedMps.isFinite()) targetSpeedMps else currentSpeedMps

    val highest = currentSpeedMps + maxAccelerationMps2 * stepLengthSeconds
    val lowest = currentSpeedMps - maxDecelerationMps2 * stepLengthSeconds

    return requested.coerceIn(lowest, highest).coerceIn(0.0, maxSpeedMps)
  }

  /**
   * Requests a lane change for a lane intent of `-1` or `1`, as long as the target lane exists on
   * this road ([HighwayLane]). Anything else is no lane change: the ego never drives off the road
   * because a fault asked it to.
   */
  private fun applyLaneIntent(
      egoId: String,
      egoState: EgoState,
      laneIntent: Int
  ): LaneChangeDirection {
    val direction = laneIntent.coerceIn(-1, 1)
    if (direction == 0) return LaneChangeDirection.NO_LANE_CHANGE

    val targetLaneIndex = egoState.laneIndex + direction
    if (HighwayLane.fromLaneIndex(targetLaneIndex) == null) {
      return LaneChangeDirection.NO_LANE_CHANGE
    }

    SumoVehicle.changeLane(egoId, targetLaneIndex, laneChangeDurationSeconds)
    return LaneChangeDirection.fromDirection(direction)
  }

  /** Holds the physical limits of the ego vehicle. */
  companion object {
    /** Highest acceleration the ego can produce [m/s²]. */
    const val PHYSICAL_MAX_ACCELERATION_MPS2 = 2.6

    /** Highest deceleration the ego can produce [m/s²], i.e. emergency braking. */
    const val PHYSICAL_MAX_DECELERATION_MPS2 = 9.0

    /** Highest speed the ego can reach [m/s] (about 250 km/h). */
    const val PHYSICAL_MAX_SPEED_MPS = 69.4

    /** Simulation step length [s], as configured in the SUMO run. */
    const val STEP_LENGTH_SECONDS = 0.1

    /** Duration [s] a lane-change request is kept in SUMO. */
    const val LANE_CHANGE_DURATION_SECONDS = 1.0
  }
}
