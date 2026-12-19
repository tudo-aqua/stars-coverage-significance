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
 * Besides the car-following values (TTC and TG to the six neighbour cells), it folds the
 * lane-change values of [LaneChangeClearance]: the clearance at each ego lane change to the target
 * lane and to the far lane beyond it (with and without a blinker toward the target lane), and the
 * clearance to vehicles next to the ego that signal a cut-in.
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
    var minLcTargetGap: Float? = null
    var minLcTargetTg: Float? = null
    var minLcFarGap: Float? = null
    var minLcFarTg: Float? = null
    var minLcFarSignalGap: Float? = null
    var minCutInSignalGap: Float? = null
    var minCutInSignalTg: Float? = null
    var nLaneChanges = 0L
    var nOtherLaneChanges = 0L
    var nTicks = 0L
    var lastEgoLane: Int? = null
    var lastLaneChangeStep: Long? = null
    /** The vehicles of the previous tick: the decision state of a lane change. */
    var previousVehicles: List<Vehicle> = emptyList()
  }

  private val outcomes = mutableMapOf<Key, RunningOutcome>()

  /**
   * Folds [tick] into its run's outcome.
   *
   * @return The tick's own values behind the `min_*` columns (STARS ignores it; the manual replay
   *   export in `RunManualReplay.kt` prints it).
   */
  override fun evaluate(tick: TimeStep): TickValues {
    val mutantId = checkNotNull(tick.mutantId) { "Tick mutantId is null." }
    val outcome = outcomes.getOrPut(Key(tick.scenarioConfigId, mutantId)) { RunningOutcome() }
    outcome.nTicks++

    val egoLane = tick.ego.currentLane.laneIndex
    val previousEgoLane = outcome.lastEgoLane
    val laneChanged = previousEgoLane != null && egoLane != previousEgoLane
    val afterLc =
        if (laneChanged) {
          outcome.nLaneChanges++
          outcome.lastLaneChangeStep = outcome.nTicks
          true
        } else {
          outcome.lastLaneChangeStep?.let { outcome.nTicks - it <= LC_WINDOW_TICKS } ?: false
        }
    outcome.lastEgoLane = egoLane

    val previous = outcome.previousVehicles
    val previousEgo = previous.firstOrNull { it.vehicleId == tick.ego.vehicleId }
    val atLc =
        if (laneChanged && previousEgo != null) {
          LaneChangeClearance.atLaneChange(
              ego = previousEgo,
              others = previous.filter { it.vehicleId != previousEgo.vehicleId },
              fromLane = checkNotNull(previousEgoLane),
              toLane = egoLane)
        } else null
    val previousLanes = previous.associate { it.vehicleId to it.currentLane.laneIndex }
    val otherLaneChanges =
        tick.nonEgoVehicles.count {
          val lane = it.currentLane.laneIndex
          val before = previousLanes[it.vehicleId]
          before != null && before != lane && lane - egoLane in -1..1
        }
    outcome.nOtherLaneChanges += otherLaneChanges
    outcome.previousVehicles = tick.vehiclesInTick
    val cutIns = LaneChangeClearance.signallingCutIns(tick.ego, tick.nonEgoVehicles)

    val egoInAccident =
        tick.collisionsInTick.any {
          it.colliderVehicle.vehicleId == tick.ego.vehicleId ||
              it.victimVehicle.vehicleId == tick.ego.vehicleId
        }
    if (egoInAccident) {
      outcome.accidentAny = true
      if (outcome.firstAccidentTick == null) outcome.firstAccidentTick = tick.tickTimeMillis
    }

    val d = tick.egoSurroundingVehicleDistances
    val egoSpeed = tick.ego.speedMetersPerSecond
    val rearTtc = ttcBehind(d?.rearMeters, d?.rearSpeedMps, egoSpeed)
    val rearTg = tgNeighbor(d?.rearMeters, d?.rearSpeedMps)
    val v =
        TickValues(
            tickTimeMillis = tick.tickTimeMillis,
            egoLane = egoLane,
            egoSpeedMps = egoSpeed,
            inLaneChangeWindow = afterLc,
            egoInAccident = egoInAccident,
            frontTtc = ttcAhead(d?.frontMeters, d?.frontSpeedMps, egoSpeed),
            frontTg = tgEgo(d?.frontMeters, egoSpeed),
            rearTtc = rearTtc,
            rearTg = rearTg,
            rearTtcAfterLc = rearTtc.takeIf { afterLc },
            rearTgAfterLc = rearTg.takeIf { afterLc },
            frontLeftTtc = ttcAhead(d?.frontLeftMeters, d?.frontLeftSpeedMps, egoSpeed),
            frontLeftTg = tgEgo(d?.frontLeftMeters, egoSpeed),
            frontRightTtc = ttcAhead(d?.frontRightMeters, d?.frontRightSpeedMps, egoSpeed),
            frontRightTg = tgEgo(d?.frontRightMeters, egoSpeed),
            rearLeftTtc = ttcBehind(d?.rearLeftMeters, d?.rearLeftSpeedMps, egoSpeed),
            rearLeftTg = tgNeighbor(d?.rearLeftMeters, d?.rearLeftSpeedMps),
            rearRightTtc = ttcBehind(d?.rearRightMeters, d?.rearRightSpeedMps, egoSpeed),
            rearRightTg = tgNeighbor(d?.rearRightMeters, d?.rearRightSpeedMps),
            lcTargetGap = atLc?.targetGapMeters?.toFloat(),
            lcTargetTg = atLc?.targetTgSeconds?.toFloat(),
            lcFarGap = atLc?.farGapMeters?.toFloat(),
            lcFarTg = atLc?.farTgSeconds?.toFloat(),
            lcFarSignalGap = atLc?.farSignalGapMeters?.toFloat(),
            cutInSignalGap =
                cutIns.minOfOrNull { LaneChangeClearance.clearance(tick.ego, it) }?.toFloat(),
            cutInSignalTg =
                cutIns
                    .mapNotNull { LaneChangeClearance.timeGap(tick.ego, it) }
                    .minOrNull()
                    ?.toFloat(),
            otherLaneChanges = otherLaneChanges,
        )

    outcome.minFrontTtc = minOfNullable(outcome.minFrontTtc, v.frontTtc)
    outcome.minFrontTg = minOfNullable(outcome.minFrontTg, v.frontTg)
    outcome.minRearTtc = minOfNullable(outcome.minRearTtc, v.rearTtc)
    outcome.minRearTg = minOfNullable(outcome.minRearTg, v.rearTg)
    outcome.minRearTtcAfterLc = minOfNullable(outcome.minRearTtcAfterLc, v.rearTtcAfterLc)
    outcome.minRearTgAfterLc = minOfNullable(outcome.minRearTgAfterLc, v.rearTgAfterLc)
    outcome.minFrontLeftTtc = minOfNullable(outcome.minFrontLeftTtc, v.frontLeftTtc)
    outcome.minFrontLeftTg = minOfNullable(outcome.minFrontLeftTg, v.frontLeftTg)
    outcome.minFrontRightTtc = minOfNullable(outcome.minFrontRightTtc, v.frontRightTtc)
    outcome.minFrontRightTg = minOfNullable(outcome.minFrontRightTg, v.frontRightTg)
    outcome.minRearLeftTtc = minOfNullable(outcome.minRearLeftTtc, v.rearLeftTtc)
    outcome.minRearLeftTg = minOfNullable(outcome.minRearLeftTg, v.rearLeftTg)
    outcome.minRearRightTtc = minOfNullable(outcome.minRearRightTtc, v.rearRightTtc)
    outcome.minRearRightTg = minOfNullable(outcome.minRearRightTg, v.rearRightTg)
    outcome.minLcTargetGap = minOfNullable(outcome.minLcTargetGap, v.lcTargetGap)
    outcome.minLcTargetTg = minOfNullable(outcome.minLcTargetTg, v.lcTargetTg)
    outcome.minLcFarGap = minOfNullable(outcome.minLcFarGap, v.lcFarGap)
    outcome.minLcFarTg = minOfNullable(outcome.minLcFarTg, v.lcFarTg)
    outcome.minLcFarSignalGap = minOfNullable(outcome.minLcFarSignalGap, v.lcFarSignalGap)
    outcome.minCutInSignalGap = minOfNullable(outcome.minCutInSignalGap, v.cutInSignalGap)
    outcome.minCutInSignalTg = minOfNullable(outcome.minCutInSignalTg, v.cutInSignalTg)
    return v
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
              minLcTargetGap = outcome.minLcTargetGap,
              minLcTargetTg = outcome.minLcTargetTg,
              minLcFarGap = outcome.minLcFarGap,
              minLcFarTg = outcome.minLcFarTg,
              minLcFarSignalGap = outcome.minLcFarSignalGap,
              minCutInSignalGap = outcome.minCutInSignalGap,
              minCutInSignalTg = outcome.minCutInSignalTg,
              nLaneChanges = outcome.nLaneChanges,
              nOtherLaneChanges = outcome.nOtherLaneChanges,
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

  /** See [SurroundingTimes.ttcAhead]. */
  private fun ttcAhead(dist: Double?, neighborSpeed: Double?, egoSpeed: Float): Float? =
      SurroundingTimes.ttcAhead(dist, neighborSpeed, egoSpeed.toDouble())?.toFloat()

  /** See [SurroundingTimes.ttcBehind]. */
  private fun ttcBehind(dist: Double?, neighborSpeed: Double?, egoSpeed: Float): Float? =
      SurroundingTimes.ttcBehind(dist, neighborSpeed, egoSpeed.toDouble())?.toFloat()

  /** See [SurroundingTimes.tgEgo]. */
  private fun tgEgo(dist: Double?, egoSpeed: Float): Float? =
      SurroundingTimes.tgEgo(dist, egoSpeed.toDouble())?.toFloat()

  /** See [SurroundingTimes.tgNeighbor]. */
  private fun tgNeighbor(dist: Double?, neighborSpeed: Double?): Float? =
      SurroundingTimes.tgNeighbor(dist, neighborSpeed)?.toFloat()

  private fun minOfNullable(a: Float?, b: Float?): Float? =
      when {
        a == null -> b
        b == null -> a
        else -> minOf(a, b)
      }

  /**
   * The values of one tick that the `min_*` columns of `scenario_mutant_outcomes` are the minimum
   * of; `null` where the value is not finite (see [SurroundingTimes]) or, for the lane-change
   * values, where the tick has no ego lane change or no vehicle on that lane (see
   * [LaneChangeClearance]).
   *
   * @property tickTimeMillis Simulation time of the tick.
   * @property egoLane Lane index of the ego.
   * @property egoSpeedMps Speed of the ego (m/s).
   * @property inLaneChangeWindow Whether the tick lies within [LC_WINDOW_TICKS] after an ego lane
   *   change; only then are [rearTtcAfterLc] and [rearTgAfterLc] set.
   * @property egoInAccident Whether the ego collides in this tick.
   * @property frontTtc This tick's value of `min_front_ttc`.
   * @property frontTg This tick's value of `min_front_tg`.
   * @property rearTtc This tick's value of `min_rear_ttc`.
   * @property rearTg This tick's value of `min_rear_tg`.
   * @property rearTtcAfterLc This tick's value of `min_rear_ttc_after_lc`.
   * @property rearTgAfterLc This tick's value of `min_rear_tg_after_lc`.
   * @property frontLeftTtc This tick's value of `min_front_left_ttc`.
   * @property frontLeftTg This tick's value of `min_front_left_tg`.
   * @property frontRightTtc This tick's value of `min_front_right_ttc`.
   * @property frontRightTg This tick's value of `min_front_right_tg`.
   * @property rearLeftTtc This tick's value of `min_rear_left_ttc`.
   * @property rearLeftTg This tick's value of `min_rear_left_tg`.
   * @property rearRightTtc This tick's value of `min_rear_right_ttc`.
   * @property rearRightTg This tick's value of `min_rear_right_tg`.
   * @property lcTargetGap This tick's value of `min_lc_target_gap_m`; set only on the tick at which
   *   the ego's lane differs from the previous tick, from the vehicles of the previous tick.
   * @property lcTargetTg This tick's value of `min_lc_target_tg_s`, like [lcTargetGap].
   * @property lcFarGap This tick's value of `min_lc_far_gap_m`, like [lcTargetGap].
   * @property lcFarTg This tick's value of `min_lc_far_tg_s`, like [lcTargetGap].
   * @property lcFarSignalGap This tick's value of `min_lc_far_signal_gap_m`, like [lcTargetGap].
   * @property cutInSignalGap This tick's value of `min_cut_in_signal_gap_m`.
   * @property cutInSignalTg This tick's value of `min_cut_in_signal_tg_s`.
   * @property otherLaneChanges Lane changes of other vehicles in this tick that end within one lane
   *   of the ego; their sum is `n_other_lane_changes`.
   */
  data class TickValues(
      val tickTimeMillis: Long,
      val egoLane: Int,
      val egoSpeedMps: Float,
      val inLaneChangeWindow: Boolean,
      val egoInAccident: Boolean,
      val frontTtc: Float?,
      val frontTg: Float?,
      val rearTtc: Float?,
      val rearTg: Float?,
      val rearTtcAfterLc: Float?,
      val rearTgAfterLc: Float?,
      val frontLeftTtc: Float?,
      val frontLeftTg: Float?,
      val frontRightTtc: Float?,
      val frontRightTg: Float?,
      val rearLeftTtc: Float?,
      val rearLeftTg: Float?,
      val rearRightTtc: Float?,
      val rearRightTg: Float?,
      val lcTargetGap: Float? = null,
      val lcTargetTg: Float? = null,
      val lcFarGap: Float? = null,
      val lcFarTg: Float? = null,
      val lcFarSignalGap: Float? = null,
      val cutInSignalGap: Float? = null,
      val cutInSignalTg: Float? = null,
      val otherLaneChanges: Int = 0,
  ) {
    /**
     * The minimised values keyed by their column name without the `min_` prefix, in table order.
     * Names ending in `_m` are metres, all others seconds.
     */
    val timeValues: List<Pair<String, Float?>>
      get() =
          listOf(
              "front_ttc" to frontTtc,
              "front_tg" to frontTg,
              "rear_ttc" to rearTtc,
              "rear_tg" to rearTg,
              "rear_ttc_after_lc" to rearTtcAfterLc,
              "rear_tg_after_lc" to rearTgAfterLc,
              "front_left_ttc" to frontLeftTtc,
              "front_left_tg" to frontLeftTg,
              "front_right_ttc" to frontRightTtc,
              "front_right_tg" to frontRightTg,
              "rear_left_ttc" to rearLeftTtc,
              "rear_left_tg" to rearLeftTg,
              "rear_right_ttc" to rearRightTtc,
              "rear_right_tg" to rearRightTg,
              "lc_target_gap_m" to lcTargetGap,
              "lc_target_tg_s" to lcTargetTg,
              "lc_far_gap_m" to lcFarGap,
              "lc_far_tg_s" to lcFarTg,
              "lc_far_signal_gap_m" to lcFarSignalGap,
              "cut_in_signal_gap_m" to cutInSignalGap,
              "cut_in_signal_tg_s" to cutInSignalTg,
          )
  }

  companion object {
    /**
     * Ticks (steps, not milliseconds) after an ego lane change that count for `*AfterLc` (2 s at
     * 100 ms).
     */
    const val LC_WINDOW_TICKS: Long = 20
  }
}
