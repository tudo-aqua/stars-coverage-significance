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

package tools.aqua.stars.sumo.mutants

import kotlin.math.sqrt
import org.eclipse.sumo.libsumo.Simulation
import org.eclipse.sumo.libsumo.Vehicle as SumoVehicle
import tools.aqua.stars.sumo.ControlCommand
import tools.aqua.stars.sumo.EgoState
import tools.aqua.stars.sumo.Mutant
import tools.aqua.stars.sumo.MutantManeuver
import tools.aqua.stars.sumo.SafetyCheck
import tools.aqua.stars.sumo.SafetyCheckCounters
import tools.aqua.stars.sumo.VehicleActuator

/**
 * Layered highway autopilot: adaptive cruise control plus lane changes, arranged so that every
 * hazard is covered by two checks that do not share their view of the scene.
 *
 * The design and its rationale are in `docs/v2-scenarios-and-mutants-plan.md` section 9; the short
 * version:
 * - **Perception** is built twice per tick, once per consumer stage, from *different* libsumo
 *   primitives: the planner's scene comes from SUMO's relational queries (`getLeader`,
 *   `getNeighbors`), the supervisor's from raw geometry (`getIDList`, `getLaneIndex`,
 *   `getLanePosition`, `getSpeed`). A fault in one stage therefore cannot corrupt the other's
 *   picture of the world.
 * - **The planner** proposes a speed and a lane intent from its own scene, keeping to comfort
 *   bounds.
 * - **The supervisor** recomputes the hazards from its own scene and may only restrict: it lowers
 *   the speed to its ceiling, raises it off an unnecessarily hard brake, and vetoes the lane
 *   intent. It never raises the speed above the plan and never invents a lane change.
 * - **[VehicleActuator]** applies the physical limits and talks to SUMO. It is the one layer that
 *   is not mutated.
 *
 * The supervisor's model is deliberately coarser than the planner's (worst-case constant
 * deceleration, own and target lane only, no relative-speed term, a constant vehicle-length
 * allowance instead of real lengths). That is what keeps a planner fault from being masked
 * everywhere: coverage is wide but thin where closing speeds are highest and a drawn position sits
 * near the edge of its cell, which is the rare band the speed grid exists to reach (section 9.4).
 *
 * Every field below is a mutation point; the actuator's limits are not. Extends [Mutant].
 *
 * @property checkCounters Per-run counts of which hazard checks ran and which constrained the
 *   decision, for the acceptance measurement of roadmap item 5 (section 9.6).
 */
class AutopilotMutant147 : Mutant() {

  // -------------------- Perception parameters --------------------
  /** The distance ahead to look for the leader on the ego's own lane. */
  var leaderLookAheadInMeters = 200.0

  /** The distance to look for neighbours on the lanes next to the ego. */
  var neighborLookAheadInMeters = 150.0

  /** The distance ahead and behind the supervisor's own scan covers. */
  var supervisorScanRangeInMeters = 250.0

  /** Vehicle length the supervisor assumes for every vehicle, instead of reading real lengths. */
  var supervisorAssumedVehicleLengthInMeters = 5.0

  // -------------------- Planner parameters: speed --------------------
  /** The cruise speed in meters per second. */
  var cruiseSpeedInMps = 27.77

  /** The time headway to the leader in seconds. */
  var timeHeadwayToLeaderInSeconds = 1.0

  /** The minimum gap to the leading vehicle in meters. */
  var minGapToLeadingInMeters = 2.5

  /** Gain applied to the gap error term (`gap - desiredGap`). */
  var gapGain = 0.5

  /** Gain applied to the relative speed term (`vLeader - vEgo`). */
  var relativeSpeedGain = 0.2

  /** If `gap < hardBrakeGapFactor * desiredGap`, bias the target speed further towards braking. */
  var hardBrakeGapFactor = 0.6

  /** Weight of the gap error in that extra braking bias. */
  var hardBrakePenaltyGain = 0.3

  /** Deceleration the planner keeps to on its own [m/s²]; the supervisor may ask for more. */
  var comfortDecelerationInMps2 = 4.5

  /** The minimum target speed in meters per second. */
  var minTargetSpeedMps = 0.0

  /** The step length in seconds. */
  var stepLengthSeconds = 0.1

  // -------------------- Planner parameters: lane change --------------------
  /** Seconds to wait after a lane change before considering the next one. */
  var laneChangeCooldownInSeconds = 20.0

  /** Minimum speed gain [m/s] that makes a lane change worthwhile. */
  var laneChangeMinGainInMps = 1.0

  /** Free distance required ahead on the target lane. */
  var laneChangeTargetFrontGapInMeters = 20.0

  /** Time gap required to the vehicle behind on the target lane [s]. */
  var laneChangeTargetRearGapInSeconds = 1.0

  /**
   * Factor on [laneChangeTargetFrontGapInMeters] that leaves room for a second vehicle entering the
   * same lane from the other side (hazard H3, planner side).
   */
  var laneChangeMergeMarginFactor = 2.0

  /** Whether to prefer the left lane when both directions are equally good. */
  var preferLeftLane = true

  /** Gap factor below which the ego counts as stuck behind its leader. */
  var stuckGapFactor = 1.0

  /** Speed difference [m/s] below which the leader counts as slower, for being stuck. */
  var stuckSpeedDeltaMps = 0.5

  /** Weight for the side-lane speed-gain term in lane-change scoring. */
  var sideLeaderWeight = 1.0

  // -------------------- Supervisor parameters --------------------
  /** Deceleration the supervisor assumes the ego can reach [m/s²]. */
  var supervisorEgoDecelerationInMps2 = 7.0

  /** Deceleration the supervisor assumes any other vehicle may apply [m/s²]. */
  var supervisorOtherDecelerationInMps2 = 9.0

  /** Reaction allowance of the supervisor's braking inequality [s]. */
  var supervisorReactionSeconds = 0.1

  /** Standstill gap the supervisor keeps [m]. */
  var supervisorStandstillGapInMeters = 2.5

  /** Deceleration [m/s²] the supervisor is willing to impose on the vehicle behind. */
  var supervisorRearDecelerationLimitInMps2 = 3.0

  /** Free distance required ahead on every lane of the chosen side. */
  var supervisorCorridorFrontGapInMeters = 20.0

  /** Free distance required behind on every lane of the chosen side. */
  var supervisorCorridorBackGapInMeters = 15.0

  /** Counts of the hazard checks of this run; see section 9.6. */
  val checkCounters = SafetyCheckCounters()

  private val actuator = VehicleActuator()

  private var lastLaneChangeSimTimeInSeconds = -1e9

  /**
   * What the planner's perception reports about the lanes next to the ego.
   *
   * "Nothing seen" is a flag plus a sentinel, not a `null`: an absent vehicle is an infinite gap at
   * speed zero. Nullable numbers here would make the stages depend on smart casts, and a mutated
   * `&&` in a null check then produces code that does not compile instead of a controller that
   * drives badly, which costs a mutation point for a reason that has nothing to do with driving.
   */
  private data class PerceivedSide(
      val blockedAhead: Boolean,
      val blockedBehind: Boolean,
      val hasAhead: Boolean,
      val aheadGapMeters: Double,
      val aheadSpeedMps: Double,
      val hasBehind: Boolean,
      val behindGapMeters: Double,
      val behindSpeedMps: Double,
  )

  /** The scene the planner decides on: own-lane leader plus the lanes to either side. */
  private data class PlannerScene(
      val hasLeader: Boolean,
      val leaderGapMeters: Double,
      val leaderSpeedMps: Double,
      val left: PerceivedSide,
      val right: PerceivedSide,
  )

  /** One vehicle as the supervisor sees it: lane, signed distance to the ego, speed. */
  private data class SeenVehicle(
      val laneIndex: Int,
      val deltaMeters: Double,
      val speedMps: Double,
  )

  /** The scene the supervisor checks against, rebuilt from raw positions. */
  private data class SupervisorScene(val vehicles: List<SeenVehicle>)

  /** A lane direction the planner scored. */
  private data class LaneEval(val dir: Int, val feasible: Boolean, val score: Double)

  // -------------------- Public tick --------------------
  override fun controlTick(egoId: String): MutantManeuver {
    val ego = actuator.readEgoState(egoId)

    val plannerScene = perceiveForPlanner(egoId)
    val supervisorScene = perceiveForSupervisor(egoId, ego)

    val plan = plan(ego, plannerScene)
    val supervised = supervise(ego, supervisorScene, plan)

    if (supervised.laneIntent != 0) lastLaneChangeSimTimeInSeconds = Simulation.getTime()

    return actuator.apply(egoId, ego, supervised)
  }

  // -------------------- Perception: planner --------------------
  /**
   * Builds the planner's scene from SUMO's relational queries only. Everything the planner knows
   * about another vehicle enters here, so a fault in this function is a perception fault: a cell
   * that is never seen, or one filed under the wrong side.
   */
  private fun perceiveForPlanner(egoId: String): PlannerScene {
    val leader =
        runCatching { SumoVehicle.getLeader(egoId, leaderLookAheadInMeters) }
            .getOrNull()
            ?.takeIf { it.first.isNotEmpty() }

    return PlannerScene(
        hasLeader = leader != null,
        leaderGapMeters = leader?.second ?: Double.POSITIVE_INFINITY,
        leaderSpeedMps = leader?.let { SumoVehicle.getSpeed(it.first) } ?: 0.0,
        left = perceiveSide(egoId, dir = 1),
        right = perceiveSide(egoId, dir = 0 - 1))
  }

  /**
   * One side of the ego, from `getNeighbors`. Mode bits:
   * - 2^0: right neighbours (else left)
   * - 2^1: ahead (else behind)
   * - 2^2: blocking only (else all)
   */
  private fun perceiveSide(egoId: String, dir: Int): PerceivedSide {
    val wantRight = dir < 0
    val wantLeft = dir > 0
    if (!wantLeft && !wantRight) {
      return PerceivedSide(
          blockedAhead = true,
          blockedBehind = true,
          hasAhead = false,
          aheadGapMeters = Double.POSITIVE_INFINITY,
          aheadSpeedMps = 0.0,
          hasBehind = false,
          behindGapMeters = Double.POSITIVE_INFINITY,

          /**
           * AUTO GENERATED COMMENT Mutation Operator: LiteralOffByOneOperator Line number: 263 Id:
           * ccbeab05-3f40-40b5-9749-31ba7fd1d325, Old Operator: 0.0, New Operator: (-0.1)
           */
          behindSpeedMps = (-0.1))
    }

    val bitRight = 1
    val bitAhead = 2
    val bitBlockingOnly = 4

    val rightBit = if (wantRight) bitRight else 0

    val blockingAhead = neighborsOf(egoId, bitBlockingOnly or rightBit or bitAhead)
    val blockingBehind = neighborsOf(egoId, bitBlockingOnly or rightBit)

    val nearestAhead = nearestNeighbor(neighborsOf(egoId, rightBit or bitAhead))
    val nearestBehind = nearestNeighbor(neighborsOf(egoId, rightBit))

    return PerceivedSide(
        blockedAhead = blockingAhead.isNotEmpty(),
        blockedBehind = blockingBehind.isNotEmpty(),
        hasAhead = nearestAhead != null,
        aheadGapMeters = nearestAhead?.second ?: Double.POSITIVE_INFINITY,
        aheadSpeedMps = nearestAhead?.let { SumoVehicle.getSpeed(it.first) } ?: 0.0,
        hasBehind = nearestBehind != null,
        behindGapMeters = nearestBehind?.second ?: Double.POSITIVE_INFINITY,
        behindSpeedMps = nearestBehind?.let { SumoVehicle.getSpeed(it.first) } ?: 0.0)
  }

  private fun neighborsOf(egoId: String, mode: Int): List<Pair<String, Double>> =
      runCatching { SumoVehicle.getNeighbors(egoId, mode) }
          .getOrNull()
          .orEmpty()
          .map { it.first to it.second }

  /**
   * Nearest neighbour inside [neighborLookAheadInMeters]. Written as a readable loop on purpose:
   * more mutation points, and this is where a cell goes missing when one of them is mutated.
   */
  private fun nearestNeighbor(neighbors: List<Pair<String, Double>>): Pair<String, Double>? {
    var best: Pair<String, Double>? = null
    var bestDist = Double.POSITIVE_INFINITY
    for (neighbor in neighbors) {
      val id = neighbor.first
      val dist = neighbor.second

      if (id.isEmpty()) continue
      if (dist <= 0.0) continue
      if (dist > neighborLookAheadInMeters) continue

      if (dist < bestDist) {
        best = neighbor
        bestDist = dist
      }
    }
    return best
  }

  // -------------------- Perception: supervisor --------------------
  /**
   * Builds the supervisor's scene from raw geometry: every vehicle on the ego's road within
   * [supervisorScanRangeInMeters], with its lane, its signed distance to the ego (positive ahead)
   * and its speed. No relational query is used, so this picture is independent of the planner's.
   */
  private fun perceiveForSupervisor(egoId: String, ego: EgoState): SupervisorScene {
    val vehicles = mutableListOf<SeenVehicle>()

    for (otherId in SumoVehicle.getIDList()) {
      if (otherId == egoId) continue
      if (SumoVehicle.getRoadID(otherId) != ego.roadId) continue

      val delta = SumoVehicle.getLanePosition(otherId) - ego.lanePositionMeters
      if (delta > supervisorScanRangeInMeters) continue
      if (delta < 0.0 - supervisorScanRangeInMeters) continue

      vehicles +=
          SeenVehicle(
              laneIndex = SumoVehicle.getLaneIndex(otherId),
              deltaMeters = delta,
              speedMps = SumoVehicle.getSpeed(otherId))
    }

    return SupervisorScene(vehicles)
  }

  // -------------------- Planner --------------------
  private fun plan(ego: EgoState, scene: PlannerScene): ControlCommand =
      ControlCommand(
          targetSpeedMps = planSpeed(ego, scene), laneIntent = planLaneChange(ego, scene))

  /**
   * Hazard H1, planner side: follow the leader with a gap-error and relative-speed law, then hazard
   * H5, planner side: do not brake harder than [comfortDecelerationInMps2] on the planner's own
   * initiative. The supervisor may still demand more.
   */
  private fun planSpeed(ego: EgoState, scene: PlannerScene): Double {
    val desiredGap = minGapToLeadingInMeters + timeHeadwayToLeaderInSeconds * ego.speedMps

    var target = cruiseSpeedInMps

    val gap = scene.leaderGapMeters
    val leaderSpeed = scene.leaderSpeedMps
    if (scene.hasLeader) {
      val gapError = gap - desiredGap
      val relSpeed = leaderSpeed - ego.speedMps

      val followProposal = leaderSpeed + gapGain * gapError + relativeSpeedGain * relSpeed
      if (followProposal < target) target = followProposal

      if (gap < hardBrakeGapFactor * desiredGap) {
        val penalty = absVal(gapError) * hardBrakePenaltyGain
        val hardProposal = leaderSpeed - penalty
        if (hardProposal < target) target = hardProposal
      }
    }
    checkCounters.record(SafetyCheck.H1_PLANNER_FOLLOW, target < cruiseSpeedInMps)

    val comfortFloor = ego.speedMps - comfortDecelerationInMps2 * stepLengthSeconds
    val comfortLimited = target < comfortFloor
    checkCounters.record(SafetyCheck.H5_PLANNER_COMFORT_DECELERATION, comfortLimited)
    if (comfortLimited) target = comfortFloor

    if (target < minTargetSpeedMps) target = minTargetSpeedMps
    if (target > cruiseSpeedInMps) target = cruiseSpeedInMps

    return target
  }

  /** Scores both directions and returns the lane intent, or `0` for staying. */
  private fun planLaneChange(ego: EgoState, scene: PlannerScene): Int {
    val now = Simulation.getTime()
    if (now - lastLaneChangeSimTimeInSeconds < laneChangeCooldownInSeconds) return 0

    val stuck = isStuck(ego, scene)
    val curLeaderSpeed = if (scene.hasLeader) scene.leaderSpeedMps else cruiseSpeedInMps

    val left = evaluateSide(scene.left, dir = 1, stuck = stuck, curLeaderSpeed = curLeaderSpeed)
    val right =
        evaluateSide(scene.right, dir = 0 - 1, stuck = stuck, curLeaderSpeed = curLeaderSpeed)

    return chooseDirection(left, right)
  }

  private fun isStuck(ego: EgoState, scene: PlannerScene): Boolean {
    if (!scene.hasLeader) return false

    val gap = scene.leaderGapMeters
    val leaderSpeed = scene.leaderSpeedMps

    val desiredGap = minGapToLeadingInMeters + timeHeadwayToLeaderInSeconds * ego.speedMps
    val tooClose = gap < stuckGapFactor * desiredGap
    val leaderSlower = (leaderSpeed + stuckSpeedDeltaMps) < ego.speedMps

    return tooClose && leaderSlower
  }

  /**
   * The planner's three lane-change checks, each covering one hazard from the planner side:
   * - H2: the target lane must report no blocking neighbour ahead or behind.
   * - H3: the gap ahead must be [laneChangeMergeMarginFactor] times the required one, so a second
   *   vehicle entering the same lane from the other side still fits. The planner cannot see
   *   non-adjacent lanes at all, so its contribution to H3 is this margin; the geometric check is
   *   the supervisor's corridor scan.
   * - H4: the vehicle behind on the target lane must stay [laneChangeTargetRearGapInSeconds] away
   *   in time.
   */
  private fun evaluateSide(
      side: PerceivedSide,
      dir: Int,
      stuck: Boolean,
      curLeaderSpeed: Double
  ): LaneEval {
    val infeasible = LaneEval(dir, feasible = false, score = Double.NEGATIVE_INFINITY)

    val targetLaneFree = !side.blockedAhead && !side.blockedBehind
    checkCounters.record(SafetyCheck.H2_PLANNER_TARGET_LANE, !targetLaneFree)
    if (!targetLaneFree) return infeasible

    val aheadGap = side.aheadGapMeters
    val mergeRoom = aheadGap >= laneChangeMergeMarginFactor * laneChangeTargetFrontGapInMeters
    checkCounters.record(SafetyCheck.H3_PLANNER_MERGE_MARGIN, !mergeRoom)
    if (!mergeRoom) return infeasible

    val rearTimeGap = rearTimeGapSeconds(side)
    val rearRoom = rearTimeGap >= laneChangeTargetRearGapInSeconds
    checkCounters.record(SafetyCheck.H4_PLANNER_REAR_GAP, !rearRoom)
    if (!rearRoom) return infeasible

    val sideLeaderSpeed = if (side.hasAhead) side.aheadSpeedMps else cruiseSpeedInMps
    val gain = sideLeaderSpeed - curLeaderSpeed
    val stuckBonus = if (stuck) 0.5 * laneChangeMinGainInMps else 0.0

    val score = sideLeaderWeight * gain + stuckBonus
    val feasible = stuck || (score > laneChangeMinGainInMps)

    return LaneEval(dir, feasible = feasible, score = score)
  }

  private fun rearTimeGapSeconds(side: PerceivedSide): Double {
    if (!side.hasBehind) return Double.POSITIVE_INFINITY

    val gap = side.behindGapMeters
    val speed = side.behindSpeedMps
    if (speed <= 0.0) return Double.POSITIVE_INFINITY
    return gap / speed
  }

  private fun chooseDirection(left: LaneEval, right: LaneEval): Int {
    val leftOk = left.feasible
    val rightOk = right.feasible

    if (!leftOk && !rightOk) return 0
    if (leftOk && !rightOk) return left.dir
    if (!leftOk && rightOk) return right.dir

    return if (left.score > right.score) left.dir
    else if (right.score > left.score) right.dir else if (preferLeftLane) left.dir else right.dir
  }

  // -------------------- Supervisor --------------------
  /**
   * Restricts the plan, never extends it: the speed is capped by the supervisor's own ceiling (H1),
   * lifted off an unnecessarily hard brake as long as that stays below the ceiling (H5), and the
   * lane intent is dropped unless the supervisor's own scene agrees it is safe (H2 to H4).
   */
  private fun supervise(
      ego: EgoState,
      scene: SupervisorScene,
      plan: ControlCommand
  ): ControlCommand {
    val ceiling = speedCeiling(ego, scene, plan.laneIntent)
    var speed = plan.targetSpeedMps

    val capped = speed > ceiling
    checkCounters.record(SafetyCheck.H1_SUPERVISOR_CEILING, capped)
    if (capped) speed = ceiling

    val floor = brakeFloor(ego, scene)
    val lifted = speed < floor && floor <= ceiling
    checkCounters.record(SafetyCheck.H5_SUPERVISOR_BRAKE_FLOOR, lifted)
    if (lifted) speed = floor

    var laneIntent = plan.laneIntent
    if (laneIntent != 0 && !laneChangeAllowed(ego, scene, laneIntent)) laneIntent = 0

    return ControlCommand(speed, laneIntent)
  }

  /**
   * Hazard H1, supervisor side: the highest speed from which the ego can still stop behind the
   * nearest vehicle ahead, on its own lane and, while a lane change is intended, on the target lane
   * as well. Worst case and constant deceleration, with no relative-speed term: coarser than the
   * planner's law on purpose (section 9.4).
   */
  private fun speedCeiling(ego: EgoState, scene: SupervisorScene, laneIntent: Int): Double {
    var ceiling = Double.POSITIVE_INFINITY

    var ceilingForLane = safeSpeedOnLane(scene, ego.laneIndex)
    if (ceilingForLane < ceiling) ceiling = ceilingForLane

    if (laneIntent != 0) {
      ceilingForLane = safeSpeedOnLane(scene, ego.laneIndex + laneIntent)
      if (ceilingForLane < ceiling) ceiling = ceilingForLane
    }

    return ceiling
  }

  private fun safeSpeedOnLane(scene: SupervisorScene, laneIndex: Int): Double {
    val ahead = nearestAhead(scene, laneIndex) ?: return Double.POSITIVE_INFINITY
    val gap = ahead.deltaMeters - supervisorAssumedVehicleLengthInMeters
    return safeSpeedKinematic(gap, ahead.speedMps)
  }

  /**
   * Solves `v * reaction + v² / (2 * bEgo) <= gap - standstill + vOther² / (2 * bOther)` for the
   * highest `v`, i.e. the ego may still be driving `v` if the vehicle ahead brakes as hard as it
   * can.
   */
  private fun safeSpeedKinematic(gapMeters: Double, otherSpeedMps: Double): Double {
    val bEgo = supervisorEgoDecelerationInMps2
    if (bEgo <= 0.0) return 0.0

    val bOther =
        if (supervisorOtherDecelerationInMps2 > 0.0) supervisorOtherDecelerationInMps2 else bEgo

    val netGap = gapMeters - supervisorStandstillGapInMeters
    val netGapClamped = if (netGap > 0.0) netGap else 0.0

    val otherStopDistance = (otherSpeedMps * otherSpeedMps) / (2.0 * bOther)
    val available = netGapClamped + otherStopDistance

    val bt = bEgo * supervisorReactionSeconds
    val disc = bt * bt + 2.0 * bEgo * available
    val root = if (disc > 0.0) sqrt(disc) else 0.0

    val safe = root - bt
    return if (safe > 0.0) safe else 0.0
  }

  /**
   * Hazard H5, supervisor side: the lowest speed the ego may slow to before the vehicle behind it
   * would need more than [supervisorRearDecelerationLimitInMps2] to stay clear. Zero when nobody is
   * behind, so the floor never prevents braking that H1 asks for.
   */
  private fun brakeFloor(ego: EgoState, scene: SupervisorScene): Double {
    val follower = nearestBehind(scene, ego.laneIndex) ?: return 0.0

    val gap = (0.0 - follower.deltaMeters) - supervisorAssumedVehicleLengthInMeters
    if (gap <= 0.0) return 0.0

    val limit = supervisorRearDecelerationLimitInMps2
    val squared = follower.speedMps * follower.speedMps - 2.0 * limit * gap

    return if (squared > 0.0) sqrt(squared) else 0.0
  }

  /**
   * Hazards H2 to H4, supervisor side: every lane on the chosen side has to be free inside the
   * corridor window (which also covers the vehicle merging in from the far side, H3), and the
   * vehicle behind on the target lane must not be forced into hard braking (H4).
   */
  private fun laneChangeAllowed(ego: EgoState, scene: SupervisorScene, laneIntent: Int): Boolean {
    val corridorFree = isCorridorFree(ego, scene, laneIntent)
    checkCounters.record(SafetyCheck.H2_H3_SUPERVISOR_CORRIDOR, !corridorFree)
    if (!corridorFree) return false

    // No vehicle behind is a standing follower infinitely far away, so `requiredDeceleration`
    // returns zero and the check passes without a branch on `null`.
    val rear = nearestBehind(scene, ego.laneIndex + laneIntent)
    val rearGap =
        rear?.let { (0.0 - it.deltaMeters) - supervisorAssumedVehicleLengthInMeters }
            ?: Double.POSITIVE_INFINITY
    val rearSpeed = rear?.speedMps ?: 0.0

    val required = requiredDeceleration(rearSpeed, ego.speedMps, rearGap)
    val rearSafe = required <= supervisorRearDecelerationLimitInMps2

    checkCounters.record(SafetyCheck.H4_SUPERVISOR_REAR_DECELERATION, !rearSafe)
    return rearSafe
  }

  /**
   * Conservative side-corridor check over the supervisor's own scene: no vehicle on any lane of the
   * chosen side may sit inside the window from [supervisorCorridorBackGapInMeters] behind to
   * [supervisorCorridorFrontGapInMeters] ahead of the ego. Covers two vehicles entering the same
   * lane from opposite sides, which no relational query of the planner can see.
   */
  private fun isCorridorFree(ego: EgoState, scene: SupervisorScene, laneIntent: Int): Boolean {
    for (vehicle in scene.vehicles) {
      val onChosenSide =
          if (laneIntent > 0) vehicle.laneIndex > ego.laneIndex
          else vehicle.laneIndex < ego.laneIndex
      if (!onChosenSide) continue

      val tooCloseBehind = vehicle.deltaMeters >= 0.0 - supervisorCorridorBackGapInMeters
      val tooCloseAhead = vehicle.deltaMeters <= supervisorCorridorFrontGapInMeters

      if (tooCloseBehind && tooCloseAhead) return false
    }

    return true
  }

  /** Deceleration the follower needs to keep [gapMeters] while closing in on the ego. */
  private fun requiredDeceleration(
      followerSpeedMps: Double,
      egoSpeedMps: Double,
      gapMeters: Double
  ): Double {
    if (followerSpeedMps <= egoSpeedMps) return 0.0
    if (gapMeters <= 0.0) return Double.POSITIVE_INFINITY

    val closing = followerSpeedMps - egoSpeedMps
    return (closing * closing) / (2.0 * gapMeters)
  }

  /** Nearest vehicle ahead of the ego on [laneIndex], as a readable loop (more mutation points). */
  private fun nearestAhead(scene: SupervisorScene, laneIndex: Int): SeenVehicle? {
    var best: SeenVehicle? = null
    var bestDelta = Double.POSITIVE_INFINITY
    for (vehicle in scene.vehicles) {
      if (vehicle.laneIndex != laneIndex) continue
      if (vehicle.deltaMeters <= 0.0) continue

      if (vehicle.deltaMeters < bestDelta) {
        best = vehicle
        bestDelta = vehicle.deltaMeters
      }
    }
    return best
  }

  /** Nearest vehicle behind the ego on [laneIndex]. */
  private fun nearestBehind(scene: SupervisorScene, laneIndex: Int): SeenVehicle? {
    var best: SeenVehicle? = null
    var bestDelta = Double.NEGATIVE_INFINITY
    for (vehicle in scene.vehicles) {
      if (vehicle.laneIndex != laneIndex) continue
      if (vehicle.deltaMeters >= 0.0) continue

      if (vehicle.deltaMeters > bestDelta) {
        best = vehicle
        bestDelta = vehicle.deltaMeters
      }
    }
    return best
  }

  private fun absVal(x: Double): Double = if (x < 0.0) -x else x
}
