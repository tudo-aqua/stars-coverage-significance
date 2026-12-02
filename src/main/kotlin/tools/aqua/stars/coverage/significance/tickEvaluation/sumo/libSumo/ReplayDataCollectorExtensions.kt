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

package tools.aqua.stars.coverage.significance.tickEvaluation.sumo.libSumo

import kotlinx.serialization.decodeFromString
import org.eclipse.sumo.libsumo.Simulation
import org.eclipse.sumo.libsumo.Vehicle as SumoVehicle
import org.eclipse.sumo.libsumo.VehicleType as SumoVehicleType
import tools.aqua.stars.coverage.significance.db.dataclasses.ScenarioStartingConfigurationEntry
import tools.aqua.stars.coverage.significance.db.repositories.MutantsRepository
import tools.aqua.stars.coverage.significance.tickEvaluation.db.dataclasses.MetricFailedMonitorsEntry
import tools.aqua.stars.coverage.significance.utils.jsonConfiguration
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TickVehicleSnapshot
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TimeStep
import tools.aqua.stars.data.sumo.libSumo.LibsumoDynamicDataCollector
import tools.aqua.stars.sumo.mutants.AutopilotMutants

/**
 * One vehicle to be placed when reconstructing a recorded tick.
 *
 * @property vehId SUMO vehicle id to use — reused directly from the original recording
 *   ([TickVehicleSnapshot.id]).
 * @property laneIndex SUMO lane index (0=right .. 2=left).
 * @property positionMeters Lane position (front bumper) to force-place the vehicle at.
 * @property speedMps Exact recorded speed to place the vehicle at (SUMO `departSpeed`). No
 *   acceleration field: SUMO has no reliable way to seed a vehicle's instantaneous acceleration —
 *   `vehicle.setAcceleration` only takes effect over subsequent simulated steps, and gets silently
 *   neutralized by any `vehicle.setSpeed` call on the same vehicle.
 * @property vehicleType Live SUMO vehicle-type id to spawn this vehicle as (e.g. `"mutant"` for
 *   ego, `"car_calm"`/`"car_normal"`/`"car_speedy"` for background vehicles).
 * @property isEgo Whether this placement is the ego vehicle.
 */
data class ReplayPlacement(
    val vehId: String,
    val laneIndex: Int,
    val positionMeters: Double,
    val speedMps: Double,
    val vehicleType: String,
    val isEgo: Boolean,
)

/**
 * Builds placements for every vehicle recorded in [tick]'s `allVehiclesJson` (stored compressed in
 * the `all_vehicles_json_deflate` column) — i.e. every vehicle actually present in the simulation
 * at that tick, not just the nearest one in each of the 6 `surrounding*` grid cells.
 *
 * An earlier version derived placements from the `surrounding*` columns (either as ego-relative
 * offsets, or later directly from their absolute front-bumper positions), which only ever captured
 * up to 6 neighbours — a vehicle "blocked" from being nearest (e.g. two cars ahead in the same
 * lane) was silently missing. `all_vehicles_json` (populated by [FailedMonitorsMetric] since it was
 * added) records every vehicle present at the tick, so this reconstructs the full scene instead of
 * a 6-neighbour approximation of it.
 *
 * @param tick The recorded tick to reconstruct.
 * @return Placements for every vehicle recorded at that tick.
 */
fun computeReplayPlacements(tick: MetricFailedMonitorsEntry): List<ReplayPlacement> {
  val vehicles = jsonConfiguration.decodeFromString<List<TickVehicleSnapshot>>(tick.allVehiclesJson)
  check(vehicles.any { it.ego }) { "Tick ${tick.id}'s allVehiclesJson has no ego entry" }

  return vehicles.map { v ->
    ReplayPlacement(
        vehId = v.id,
        laneIndex = v.lane,
        positionMeters = v.front.toDouble(),
        speedMps = v.speed.toDouble(),
        vehicleType = v.type,
        isEgo = v.ego,
    )
  }
}

/**
 * Reconstructs [tick]'s full traffic scene (every vehicle recorded in
 * [MetricFailedMonitorsEntry.allVehiclesJson], placed via [computeReplayPlacements] at each
 * vehicle's own recorded position/speed/ acceleration/type) in a fresh simulation, lets [mutantId]
 * take control of the ego for exactly one step, and returns the resulting next-tick [TimeStep] —
 * i.e. what that mutant would actually do faced with this exact recorded scene, and what happens
 * immediately afterwards (including collisions).
 *
 * Mirrors [LibsumoDynamicDataCollector.runGeneratedScenario]'s loop body: one [Simulation.step]
 * materializes the placed scene as "tick T" (matching the live loop's first iteration), then the
 * mutant's `controlTick` decides a maneuver from that state, then a second [Simulation.step]
 * applies it and produces "tick T+1", which is captured via the shared
 * [LibsumoDynamicDataCollector.getCurrentTimeStep].
 *
 * A thin wrapper around [replayFromTickForDuration] with `stepCount = 1` — see that function for
 * the general multi-step case (used to give a mutant lead time before a recorded tick instead of
 * placing it right at the critical moment).
 *
 * Relocated here (old-pipeline-only, tell-tale `startTick: MetricFailedMonitorsEntry` parameter)
 * alongside [replayFromTickForDuration], which it exclusively delegates to.
 *
 * @param runId Run identifier to tag the resulting [TimeStep] with (the run [tick] originated
 *   from).
 * @param tick The recorded tick to reconstruct.
 * @param scenario The scenario starting configuration [tick] belongs to (used only for [TimeStep]
 *   identifier/source labelling, exactly as in [LibsumoDynamicDataCollector.runGeneratedScenario]).
 * @param mutantId Id of the mutant which should control the ego for this one step.
 * @return The resulting next-tick [TimeStep], or `null` if the ego left the simulation.
 */
fun LibsumoDynamicDataCollector.replayTickForMutant(
    runId: Int,
    tick: MetricFailedMonitorsEntry,
    scenario: ScenarioStartingConfigurationEntry,
    mutantId: Int,
): TimeStep? =
    replayFromTickForDuration(runId, tick, scenario, mutantId, stepCount = 1).lastOrNull()

/**
 * Reconstructs [startTick]'s full traffic scene (same placement logic as [replayTickForMutant]) and
 * lets [mutantId] control the ego continuously for up to [stepCount] simulated steps — re-deciding
 * a maneuver every step, exactly like [LibsumoDynamicDataCollector.runGeneratedScenario]'s loop —
 * stopping early if a collision ends the run or the ego leaves the simulation.
 *
 * Unlike [replayTickForMutant]'s single lookahead step, this simulates an extended window. It
 * exists to test whether giving a mutant more lead time *before* a recorded near-miss/accident tick
 * — i.e. starting the reconstruction from an earlier tick and stepping forward through to (and one
 * past) the original tick's moment — is enough for it to avoid a failure that a single-step replay
 * from the critical moment itself reports as unavoidable. A single-step SUMO lane-change decision
 * from a freshly-placed vehicle can't reproduce what a background vehicle would do given a real
 * run-up (see `G0MutantCoverageReplayAnalysis`'s "lead time" docs for the full reasoning) — this
 * makes that run-up actually happen in the replay too.
 *
 * Relocated here (old-pipeline-only, tell-tale `startTick: MetricFailedMonitorsEntry` parameter)
 * from [LibsumoDynamicDataCollector] itself — `runGeneratedScenario` (used by the new pipeline)
 * stays on the class untouched. Calls [LibsumoDynamicDataCollector]'s now-`internal`
 * `reloadSimulationWithRoute`/`PlacementSpec`/`addVehicles`/`forcePlaceVehicles`/`getCurrentTimeStep`
 * members and `MUTANT_MAX_SPEED_MPS` constant.
 *
 * @param runId Run identifier to tag the resulting [TimeStep]s with.
 * @param startTick The recorded tick to reconstruct and start stepping forward from — normally an
 *   earlier tick than the one actually being investigated, found by the caller.
 * @param scenario The scenario starting configuration [startTick] belongs to.
 * @param mutantId Id of the mutant which should control the ego for every step.
 * @param stepCount Number of simulation steps to run; the mutant re-decides a maneuver on each.
 * @return The resulting [TimeStep]s, one per completed step, in order. Shorter than [stepCount] if
 *   a collision ends the run early or the ego leaves the simulation; empty if the ego wasn't
 *   present immediately after placement.
 */
fun LibsumoDynamicDataCollector.replayFromTickForDuration(
    runId: Int,
    startTick: MetricFailedMonitorsEntry,
    scenario: ScenarioStartingConfigurationEntry,
    mutantId: Int,
    stepCount: Int,
): List<TimeStep> {
  val routeId = "r_replay_${startTick.id}_$stepCount"
  reloadSimulationWithRoute(routeId)

  // Sorted by vehicle id, matching runGeneratedScenario's own insertion order — see that
  // function's matching comment for why insertion order matters (SUMO's shared per-step RNG
  // stream). Vehicle id is the one ordering key that's both deterministic and actually preserved
  // in a recorded tick (TickVehicleSnapshot.id / ReplayPlacement.vehId), unlike the live run's
  // (row, lane, position).
  val replayPlacements = computeReplayPlacements(startTick).sortedBy { it.vehId }
  val egoId = replayPlacements.first { it.isEgo }.vehId
  SumoVehicleType.copy("DEFAULT_VEHTYPE", LibsumoDynamicDataCollector.MUTANT_TYPE_ID)
  SumoVehicleType.setMaxSpeed(
      LibsumoDynamicDataCollector.MUTANT_TYPE_ID, LibsumoDynamicDataCollector.MUTANT_MAX_SPEED_MPS)

  // A recorded tick holds speeds but not the vehicles' own maximum speeds; those follow from the
  // start speeds in the scenario, under the same vehicle ids.
  val maxSpeedByVehicleId = placementSpecsOf(scenario).associate { it.vehId to it.maxSpeedMps }
  val placementSpecs =
      replayPlacements.map { rp ->
        LibsumoDynamicDataCollector.PlacementSpec(
            vehId = rp.vehId,
            typeId = if (rp.isEgo) LibsumoDynamicDataCollector.MUTANT_TYPE_ID else rp.vehicleType,
            laneIndex = rp.laneIndex,
            positionMeters = rp.positionMeters,
            speedMps = rp.speedMps,
            maxSpeedMps = maxSpeedByVehicleId[rp.vehId],
        )
      }

  val insertionOrderedSpecs = placementSpecs.sortedBy { it.vehId }

  addVehicles(insertionOrderedSpecs, routeId)
  forcePlaceVehicles(placementSpecs)

  val ticks = mutableListOf<TimeStep>()

  val placementTick =
      getCurrentTimeStep(runId, scenario.id, egoId, mutantId, scenario, ticks, null, startTick.tick)

  if (placementTick != null) ticks += placementTick

  SumoVehicle.setSpeedMode(egoId, 0)
  SumoVehicle.setLaneChangeMode(egoId, 0)

  if (egoId !in SumoVehicle.getIDList()) {
    Simulation.close()
    return emptyList()
  }

  val mutantEntry = MutantsRepository.getById(mutantId)
  checkNotNull(mutantEntry) { "No mutant found for id=$mutantId" }
  val mutant = AutopilotMutants.create(mutantEntry.mutantNumber)

  for (step in 1..stepCount) {
    Simulation.step()

    if (egoId !in SumoVehicle.getIDList()) break

    val egoManeuver = mutant.controlTick(egoId)

    val timeStep =
        getCurrentTimeStep(
            runId, scenario.id, egoId, mutantId, scenario, ticks, egoManeuver, startTick.tick)
            ?: break
    ticks += timeStep
    if (timeStep.collisionsInTick.isNotEmpty()) break
  }

  Simulation.close()
  return ticks
}
