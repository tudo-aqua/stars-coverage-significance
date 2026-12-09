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

/**
 * Time to collision (TTC) and time gap (TG) between the ego and one surrounding vehicle, from the
 * bumper gap and the two speeds.
 *
 * Shared by [ScenarioMutantOutcomeMetric] (every tick of a run) and
 * [tools.aqua.stars.coverage.significance.postEvaluation.StartScenarioFeatureExport] (the start
 * configuration), so both use the same definitions. Every function returns `null` where the value
 * is not finite: no vehicle, or not closing in.
 */
object SurroundingTimes {

  /**
   * TTC when the ego is behind the other vehicle: `gap / (egoSpeed − otherSpeed)` while closing.
   *
   * @param gapMeters Bumper gap, or `null` without a vehicle.
   * @param otherSpeedMps Speed of the vehicle ahead (m/s).
   * @param egoSpeedMps Speed of the ego (m/s).
   * @return TTC in seconds, or `null` if there is no vehicle or the ego is not closing in.
   */
  fun ttcAhead(gapMeters: Double?, otherSpeedMps: Double?, egoSpeedMps: Double): Double? {
    gapMeters ?: return null
    if (gapMeters == 0.0) return 0.0
    otherSpeedMps ?: return null
    val closing = egoSpeedMps - otherSpeedMps
    return if (closing > 0) gapMeters / closing else null
  }

  /**
   * TTC when the other vehicle is behind the ego: `gap / (otherSpeed − egoSpeed)` while closing.
   *
   * @param gapMeters Bumper gap, or `null` without a vehicle.
   * @param otherSpeedMps Speed of the vehicle behind (m/s).
   * @param egoSpeedMps Speed of the ego (m/s).
   * @return TTC in seconds, or `null` if there is no vehicle or it is not closing in.
   */
  fun ttcBehind(gapMeters: Double?, otherSpeedMps: Double?, egoSpeedMps: Double): Double? {
    gapMeters ?: return null
    if (gapMeters == 0.0) return 0.0
    otherSpeedMps ?: return null
    val closing = otherSpeedMps - egoSpeedMps
    return if (closing > 0) gapMeters / closing else null
  }

  /**
   * Time gap from the ego's perspective, `gap / egoSpeed` (vehicles ahead).
   *
   * @param gapMeters Bumper gap, or `null` without a vehicle.
   * @param egoSpeedMps Speed of the ego (m/s).
   * @return Time gap in seconds, or `null` if there is no vehicle or the ego stands still.
   */
  fun tgEgo(gapMeters: Double?, egoSpeedMps: Double): Double? {
    gapMeters ?: return null
    if (gapMeters == 0.0) return 0.0
    return if (egoSpeedMps > 0) gapMeters / egoSpeedMps else null
  }

  /**
   * Time gap from the follower's perspective, `gap / otherSpeed` (vehicles behind).
   *
   * @param gapMeters Bumper gap, or `null` without a vehicle.
   * @param otherSpeedMps Speed of the vehicle behind (m/s).
   * @return Time gap in seconds, or `null` if there is no vehicle or it stands still.
   */
  fun tgNeighbor(gapMeters: Double?, otherSpeedMps: Double?): Double? {
    gapMeters ?: return null
    if (gapMeters == 0.0) return 0.0
    otherSpeedMps ?: return null
    return if (otherSpeedMps > 0) gapMeters / otherSpeedMps else null
  }
}
