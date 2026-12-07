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

import tools.aqua.stars.core.metrics.providers.PostEvaluationMetricProvider
import tools.aqua.stars.core.metrics.providers.TickMetricProvider
import tools.aqua.stars.coverage.significance.db.dataclasses.ScenarioMutantOutcomeEntry
import tools.aqua.stars.coverage.significance.db.repositories.ScenarioMutantOutcomesRepository
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TickDifferenceMilliseconds
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TickUnitMilliseconds
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TimeStep
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.Vehicle

/**
 * Computes one [ScenarioMutantOutcomeEntry] per `(scenarioConfigId, mutantId)` run directly from
 * the tick stream, and writes it in [postEvaluate] — no per-tick row is ever persisted.
 *
 * G0 ("accident") is read straight off [TimeStep.collisionsInTick]; it doesn't need the TSC/monitor
 * machinery (the TSC is a later-stage concern, used to classify starting scenarios, not to compute
 * this outcome). The other oracles (G1-G4, I1, I2) stay computed downstream from the stored min
 * columns, as [tools.aqua.stars.coverage.significance.postEvaluation.ThresholdSweep] already does.
 *
 * @property dependsOn Optional dependency on another metric.
 */
class ScenarioMutantOutcomeMetric(override val dependsOn: Any? = null) :
    TickMetricProvider<Vehicle, TimeStep, TickUnitMilliseconds, TickDifferenceMilliseconds>,
    PostEvaluationMetricProvider<
        Vehicle, TimeStep, TickUnitMilliseconds, TickDifferenceMilliseconds> {

  private data class Key(val scenarioConfigId: Int, val mutantId: Int)

  private class RunningOutcome {
    var accidentAny = false
    var firstAccidentTick: Long? = null
    var minFrontTtc: Float? = null
    var minFrontTg: Float? = null
    var minRearTtc: Float? = null
    var minRearTg: Float? = null
    var minRearTtcAfterLc: Float? = null
    var minRearTgAfterLc: Float? = null
    var minFrontLeftTtc: Float? = null
    var minFrontLeftTg: Float? = null
    var minFrontRightTtc: Float? = null
    var minFrontRightTg: Float? = null
    var minRearLeftTtc: Float? = null
    var minRearLeftTg: Float? = null
    var minRearRightTtc: Float? = null
    var minRearRightTg: Float? = null
    var nLaneChanges = 0L
    var nTicks = 0L
    var lastEgoLane: Int? = null
    var lastLaneChangeStep: Long? = null
  }

  private val outcomes = mutableMapOf<Key, RunningOutcome>()

  override fun evaluate(tick: TimeStep): Any? {
    val mutantId = checkNotNull(tick.mutantId) { "Tick mutantId is null." }
    val outcome = outcomes.getOrPut(Key(tick.scenarioConfigId, mutantId)) { RunningOutcome() }
    outcome.nTicks++

    val egoLane = tick.ego.currentLane.laneIndex
    val afterLc =
        if (outcome.lastEgoLane != null && egoLane != outcome.lastEgoLane) {
          outcome.nLaneChanges++
          outcome.lastLaneChangeStep = outcome.nTicks
          true
        } else {
          outcome.lastLaneChangeStep?.let { outcome.nTicks - it <= LC_WINDOW_TICKS } ?: false
        }
    outcome.lastEgoLane = egoLane

    if (tick.collisionsInTick.any {
      it.colliderVehicle.vehicleId == tick.ego.vehicleId ||
          it.victimVehicle.vehicleId == tick.ego.vehicleId
    }) {
      outcome.accidentAny = true
      if (outcome.firstAccidentTick == null) outcome.firstAccidentTick = tick.tickTimeMillis
    }

    val d = tick.egoSurroundingVehicleDistances
    val egoSpeed = tick.ego.speedMetersPerSecond

    outcome.minFrontTtc =
        minOfNullable(outcome.minFrontTtc, ttcAhead(d?.frontMeters, d?.frontSpeedMps, egoSpeed))
    outcome.minFrontTg = minOfNullable(outcome.minFrontTg, tgEgo(d?.frontMeters, egoSpeed))
    outcome.minRearTtc =
        minOfNullable(outcome.minRearTtc, ttcBehind(d?.rearMeters, d?.rearSpeedMps, egoSpeed))
    outcome.minRearTg = minOfNullable(outcome.minRearTg, tgNeighbor(d?.rearMeters, d?.rearSpeedMps))
    outcome.minFrontLeftTtc =
        minOfNullable(
            outcome.minFrontLeftTtc, ttcAhead(d?.frontLeftMeters, d?.frontLeftSpeedMps, egoSpeed))
    outcome.minFrontLeftTg =
        minOfNullable(outcome.minFrontLeftTg, tgEgo(d?.frontLeftMeters, egoSpeed))
    outcome.minFrontRightTtc =
        minOfNullable(
            outcome.minFrontRightTtc,
            ttcAhead(d?.frontRightMeters, d?.frontRightSpeedMps, egoSpeed))
    outcome.minFrontRightTg =
        minOfNullable(outcome.minFrontRightTg, tgEgo(d?.frontRightMeters, egoSpeed))
    outcome.minRearLeftTtc =
        minOfNullable(
            outcome.minRearLeftTtc, ttcBehind(d?.rearLeftMeters, d?.rearLeftSpeedMps, egoSpeed))
    outcome.minRearLeftTg =
        minOfNullable(outcome.minRearLeftTg, tgNeighbor(d?.rearLeftMeters, d?.rearLeftSpeedMps))
    outcome.minRearRightTtc =
        minOfNullable(
            outcome.minRearRightTtc, ttcBehind(d?.rearRightMeters, d?.rearRightSpeedMps, egoSpeed))
    outcome.minRearRightTg =
        minOfNullable(outcome.minRearRightTg, tgNeighbor(d?.rearRightMeters, d?.rearRightSpeedMps))

    if (afterLc) {
      outcome.minRearTtcAfterLc =
          minOfNullable(
              outcome.minRearTtcAfterLc, ttcBehind(d?.rearMeters, d?.rearSpeedMps, egoSpeed))
      outcome.minRearTgAfterLc =
          minOfNullable(outcome.minRearTgAfterLc, tgNeighbor(d?.rearMeters, d?.rearSpeedMps))
    }
    return null
  }

  /** Writes the outcomes of all runs of this evaluation (one chunk) in a single transaction. */
  override fun postEvaluate(): Any? {
    ScenarioMutantOutcomesRepository.upsertAll(
        outcomes.map { (key, outcome) ->
          ScenarioMutantOutcomeEntry(
              scenarioConfigId = key.scenarioConfigId,
              mutantId = key.mutantId,
              accidentAny = outcome.accidentAny,
              firstAccidentTick = outcome.firstAccidentTick,
              minFrontTtc = outcome.minFrontTtc,
              minFrontTg = outcome.minFrontTg,
              minRearTtc = outcome.minRearTtc,
              minRearTg = outcome.minRearTg,
              minRearTtcAfterLc = outcome.minRearTtcAfterLc,
              minRearTgAfterLc = outcome.minRearTgAfterLc,
              minFrontLeftTtc = outcome.minFrontLeftTtc,
              minFrontLeftTg = outcome.minFrontLeftTg,
              minFrontRightTtc = outcome.minFrontRightTtc,
              minFrontRightTg = outcome.minFrontRightTg,
              minRearLeftTtc = outcome.minRearLeftTtc,
              minRearLeftTg = outcome.minRearLeftTg,
              minRearRightTtc = outcome.minRearRightTtc,
              minRearRightTg = outcome.minRearRightTg,
              nLaneChanges = outcome.nLaneChanges,
              nTicks = outcome.nTicks,
              nRuns = 1L,
              lcWindowTicks = LC_WINDOW_TICKS.toInt())
        })
    return null
  }

  /**
   * Prints nothing: STARS calls this after every chunk, and one line per run floods the worker
   * console. The outcomes are in `scenario_mutant_outcomes`.
   */
  override fun printPostEvaluationResult() {}

  /** TTC when ego is behind neighbor: `dist / (egoSpeed − neighborSpeed)` when closing. */
  private fun ttcAhead(dist: Double?, neighborSpeed: Double?, egoSpeed: Float): Float? {
    dist ?: return null
    if (dist == 0.0) return 0.0f
    neighborSpeed ?: return null
    val closing = egoSpeed - neighborSpeed
    return if (closing > 0) (dist / closing).toFloat() else null
  }

  /** TTC when neighbor is behind ego: `dist / (neighborSpeed − egoSpeed)` when closing. */
  private fun ttcBehind(dist: Double?, neighborSpeed: Double?, egoSpeed: Float): Float? {
    dist ?: return null
    if (dist == 0.0) return 0.0f
    neighborSpeed ?: return null
    val closing = neighborSpeed - egoSpeed
    return if (closing > 0) (dist / closing).toFloat() else null
  }

  /** Time gap from ego's perspective: `dist / egoSpeed` (front directions). */
  private fun tgEgo(dist: Double?, egoSpeed: Float): Float? {
    dist ?: return null
    if (dist == 0.0) return 0.0f
    return if (egoSpeed > 0) (dist / egoSpeed).toFloat() else null
  }

  /** Time gap from the follower's perspective: `dist / neighborSpeed` (rear directions). */
  private fun tgNeighbor(dist: Double?, neighborSpeed: Double?): Float? {
    dist ?: return null
    if (dist == 0.0) return 0.0f
    neighborSpeed ?: return null
    return if (neighborSpeed > 0) (dist / neighborSpeed).toFloat() else null
  }

  private fun minOfNullable(a: Float?, b: Float?): Float? =
      when {
        a == null -> b
        b == null -> a
        else -> minOf(a, b)
      }

  companion object {
    /**
     * Ticks (steps, not milliseconds) after an ego lane change that count for `*AfterLc` (2 s at
     * 100 ms).
     */
    const val LC_WINDOW_TICKS: Long = 20
  }
}
