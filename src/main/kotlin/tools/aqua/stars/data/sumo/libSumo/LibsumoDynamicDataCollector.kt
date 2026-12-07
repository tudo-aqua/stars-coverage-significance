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

package tools.aqua.stars.data.sumo.libSumo

import java.nio.file.Path
import java.util.ArrayList
import kotlin.io.path.Path
import org.eclipse.sumo.libsumo.Route
import org.eclipse.sumo.libsumo.Simulation
import org.eclipse.sumo.libsumo.StringVector
import org.eclipse.sumo.libsumo.Vehicle as SumoVehicle
import org.eclipse.sumo.libsumo.VehicleType as SumoVehicleType
import tools.aqua.stars.coverage.significance.EXPERIMENT_DIR
import tools.aqua.stars.coverage.significance.FCD_DIR
import tools.aqua.stars.coverage.significance.FCD_REPLAY_FILE_NAME
import tools.aqua.stars.coverage.significance.NETWORK_FILE_NAME
import tools.aqua.stars.coverage.significance.TAKE_ONLY_TICKS_AT_X_MILLIS
import tools.aqua.stars.coverage.significance.db.dataclasses.ScenarioStartingConfigurationEntry
import tools.aqua.stars.coverage.significance.db.repositories.MutantsRepository
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GeneratedScenario
import tools.aqua.stars.coverage.significance.gridTrafficGenerator.GridVehicleType
import tools.aqua.stars.coverage.significance.utils.getVehicleId
import tools.aqua.stars.coverage.significance.utils.indexedByKey
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.CollisionEvent
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.TimeStep
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.Vehicle
import tools.aqua.stars.data.sumo.dataclasses.dynamicData.VehicleType
import tools.aqua.stars.data.sumo.dataclasses.staticData.Lane
import tools.aqua.stars.data.sumo.dataclasses.staticData.RoadNetwork
import tools.aqua.stars.data.sumo.xml.SumoImporter
import tools.aqua.stars.data.sumo.xml.importer.VehicleTypesFile
import tools.aqua.stars.sumo.MutantManeuver
import tools.aqua.stars.sumo.mutants.AutopilotMutants

@Suppress("LongParameterList")

/**
 * Collector of dynamic data from a SUMO simulation using libsumo.
 *
 * @property baseDir Path to SUMO network files.
 * @property netFileName Name of SUMO network file.
 * @property vTypeAdditionalFile Name of SUMO additional file containing vehicle types.
 * @property insertionChecks SUMO insertion checks mode.
 * @property routeSteps Number of route steps per tick.
 * @property stepLength Step length in meters.
 * @property vehicleIdPrefix Prefix for vehicle ids.
 */
class LibsumoDynamicDataCollector(
    val baseDir: Path = Path(EXPERIMENT_DIR),
    val netFileName: String = NETWORK_FILE_NAME,
    val vTypeAdditionalFile: String = "vTypes.add.xml",
    val insertionChecks: String = "none",
    val routeSteps: Int = 0,
    val stepLength: Double = 0.1,
    val vehicleIdPrefix: String = "veh",
) {
  private val netFilePath: Path = baseDir.resolve(netFileName)
  private val vTypesFile: Path = baseDir.resolve(vTypeAdditionalFile)
  private val vehicleTypesFile: VehicleTypesFile = SumoImporter.parseVehicleTypesAddFile(vTypesFile)
  private val vehicleTypesById = vehicleTypesFile.vehicleTypeById
  private val roadNetwork: RoadNetwork = SumoImporter.loadRoadNetwork(netFilePath)
  private val laneById: Map<String, Lane> = roadNetwork.laneById
  private val routeEdges: List<String> =
      roadNetwork.lanes.map { it.parentEdge.edgeId }.toSet().toList()

  /**
   * Set by [runGeneratedScenario] when that run's controller threw instead of returning a maneuver,
   * and reset to `null` at the start of every run; `null` therefore means the last run's controller
   * behaved.
   *
   * Read it right after a [runGeneratedScenario] call to record the throw where the caller can
   * attribute it (the evaluation worker appends it to its chunk job's `error_text`). A collector
   * instance runs one scenario at a time, so this is only ever the latest run's error.
   */
  var lastControllerError: String? = null
    private set

  companion object {
    /**
     * Max speed (m/s) assigned to the "mutant" vType (a copy of `DEFAULT_VEHTYPE`) ego is placed
     * with. `vehicle.add`'s `departSpeed` is rejected outright if it exceeds the vType's max speed
     * — `DEFAULT_VEHTYPE`'s own built-in default isn't generous enough for every recorded ego speed
     * a lead-time replay (see
     * [tools.aqua.stars.coverage.significance.tickEvaluation.sumo.libSumo.replayFromTickForDuration])
     * can encounter, since it now visits many more ticks across a scenario's timeline than a
     * single-step replay ever did, including whatever peak speed some mutant's autopilot commanded
     * at any point. Harmless to set high: `setSpeedMode(egoId, 0)` (called right after placement)
     * already disables SUMO's own speed enforcement for ego during the actual simulation, so this
     * only affects the one-time insertion check, never the driven physics.
     *
     * Internal (not private): also used from
     * [tools.aqua.stars.coverage.significance.tickEvaluation.sumo.libSumo.replayFromTickForDuration],
     * the relocated old-pipeline-only extension function.
     */
    internal const val MUTANT_MAX_SPEED_MPS = 100.0

    /**
     * SUMO vType of the ego, a copy of `DEFAULT_VEHTYPE` with [MUTANT_MAX_SPEED_MPS].
     *
     * Internal (not private): also used from
     * [tools.aqua.stars.coverage.significance.tickEvaluation.sumo.libSumo.replayFromTickForDuration].
     */
    internal const val MUTANT_TYPE_ID = "mutant"

    /** Characters of a throwing controller's stack trace kept in [lastControllerError]. */
    private const val MAX_CONTROLLER_ERROR_CHARS = 4_000
  }

  /**
   * Run a generated scenario in libsumo and collect dynamic data.
   *
   * @param runId Run identifier.
   * @param scenario Generated scenario to run.
   * @param mutantId Id of the mutant which should be simulated.
   * @return Collected dynamic data as list of [TimeStep]s.
   */
  fun runGeneratedScenario(runId: Int, scenario: GeneratedScenario, mutantId: Int): List<TimeStep> =
      runGeneratedScenario(runId, scenario.toScenarioStartingConfigurationEntry(), mutantId)

  /**
   * Run a generated scenario in libsumo and collect dynamic data.
   *
   * The very first returned [TimeStep] (`tickTimeMillis == 0`) is the force-placed scene itself,
   * captured before any [Simulation.step] — every subsequent [TimeStep] is captured after a step,
   * as before. This gives every scenario a real t=0 anchor (e.g. for
   * [tools.aqua.stars.coverage.significance.tickEvaluation.postEvaluation.LeadTimeReplay] to
   * lead-time back to), instead of the earliest available tick always being one step (100ms) after
   * actual insertion.
   *
   * @param runId Run identifier.
   * @param scenario Database entry of the scenario to run.
   * @param mutantId Id of the mutant which should be simulated.
   * @param onlyFirstTick Whether to only run the first tick.
   * @param takeOnlyTicksAtXMillis If not null, only take ticks at multiples of this number of
   *   milliseconds. (e.g. if 1000, only take ticks at whole seconds).
   * @param maxLengthOfScenarioInSeconds If not null, only take ticks until this number of seconds
   *   into the scenario (e.g. if 10, only take ticks until 10 seconds into the scenario) *and* stop
   *   simulating there, instead of running until every vehicle has left the road. `null` keeps the
   *   full-length run (used by the manual-testing and FCD-replay entry points).
   * @param writeFCDReplayFile Whether to additionally write an FCD (floating car data) trace of
   *   this run to `$FCD_DIR/$FCD_REPLAY_FILE_NAME`, for visual playback in `sumo-gui` via
   *   `sumoData/fcdReplay/fcdReplay.py` — see `manualTesting/Main.kt`.
   * @param mutantNumber The mutant number of [mutantId] (`mutants.mutant_number`), if the caller
   *   already knows it, for example the evaluation worker, which runs one mutant per chunk; `null`
   *   looks it up in the database.
   * @return Collected dynamic data as list of [TimeStep]s.
   */
  fun runGeneratedScenario(
      runId: Int,
      scenario: ScenarioStartingConfigurationEntry,
      mutantId: Int,
      onlyFirstTick: Boolean = false,
      takeOnlyTicksAtXMillis: Long? = TAKE_ONLY_TICKS_AT_X_MILLIS.toLong(),
      maxLengthOfScenarioInSeconds: Double? = null,
      writeFCDReplayFile: Boolean = false,
      mutantNumber: Int? = null,
  ): List<TimeStep> {
    lastControllerError = null

    val routeId = "r_${scenario.id}"
    reloadSimulationWithRoute(routeId, writeFCDReplayFile)

    // Spawn vehicles from placements
    val placementSpecs = placementSpecsOf(scenario)
    val egoId =
        placementSpecs.singleOrNull { it.typeId == MUTANT_TYPE_ID }?.vehId
            ?: error("Ego not found in placements")
    SumoVehicleType.copy("DEFAULT_VEHTYPE", MUTANT_TYPE_ID)
    SumoVehicleType.setMaxSpeed(MUTANT_TYPE_ID, MUTANT_MAX_SPEED_MPS)

    // Inserted in vehicle-id order — a deterministic ordering [replayFromTickForDuration] can
    // exactly reconstruct from a recorded tick's vehicle ids alone (unlike (row, lane, position),
    // which isn't itself part of a recorded TickVehicleSnapshot). Matters because addVehicles calls
    // consume SUMO's single shared RNG stream (seed 1, used for every vehicle's per-step
    // sigma-driven car-following/lane-change noise) — inserting vehicles in a different order than
    // this desyncs which random draw lands on which vehicle at every subsequent step.
    val insertionOrderedSpecs = placementSpecs.sortedBy { it.vehId }

    // Add all vehicles first, then force-place all of them, so that all vehicleType parameters
    // are set correctly (see PlacementSpec/addVehicles/forcePlaceVehicles KDoc).
    addVehicles(insertionOrderedSpecs, routeId)
    forcePlaceVehicles(insertionOrderedSpecs)

    val ticks = mutableListOf<TimeStep>()

    // Captures the force-placed scene itself (t=0, before any Simulation.step()) as a TimeStep, so
    // it's recorded like every subsequent tick instead of being skipped — the loop below only ever
    // captures state *after* stepping, which used to mean the earliest tick anything (metric
    // recording, lead-time replays) could ever see was t=100ms, one step later than the vehicles'
    // actual insertion moment.
    val placementTick =
        getCurrentTimeStep(runId, scenario.id, egoId, mutantId, scenario, ticks, null)

    if (onlyFirstTick) return listOfNotNull(placementTick)

    if (placementTick != null) ticks += placementTick

    SumoVehicle.setSpeedMode(egoId, 0)
    SumoVehicle.setLaneChangeMode(egoId, 0)

    val autopilot =
        AutopilotMutants.create(
            mutantNumber
                ?: checkNotNull(MutantsRepository.getById(mutantId)) { "Unknown mutant $mutantId" }
                    .mutantNumber)

    // Stepping stops at the same horizon the returned tick list is cut to (below), instead of
    // simulating until every vehicle has left the road (~68s on the 2,000m road) and then throwing
    // away everything past the horizon. The kept ticks are identical either way — the horizon tick
    // itself is still simulated and captured here and then dropped by the `takeWhile` below — but
    // about 17x fewer simulation steps are paid for. Each run reloads the simulation with
    // `--seed 1` (see reloadSimulationWithRoute), so stopping early cannot shift SUMO's random
    // stream for any later run either.
    val horizonMillis = maxLengthOfScenarioInSeconds?.let { (it * 1_000L).toLong() }

    while (Simulation.getMinExpectedNumber() > 0) {
      Simulation.step()

      if (!checkEgoExistence(egoId)) break

      val egoManeuver =
          try {
            autopilot.controlTick(egoId)
          } catch (@Suppress("TooGenericExceptionCaught") throwable: Throwable) {
            // Nothing in the v1 controller can actually throw (all arithmetic is on Doubles, which
            // yield NaN/Infinity instead of raising, and there is no indexing or integer division),
            // so this is a safety net for the larger v2 controller rather than something expected
            // to fire. If it ever does, the ego has no command for this tick and runs on with speed
            // mode 0, which makes everything after it meaningless: the run is abandoned here, the
            // throw is reported in [lastControllerError] for the caller to record, and the worker
            // process stays alive instead of dying on one bad tick.
            lastControllerError =
                "controller threw at t=${Simulation.getTime()}s, run abandoned: " +
                    throwable.stackTraceToString().take(MAX_CONTROLLER_ERROR_CHARS)
            System.err.println("scenario=${scenario.id} mutant=$mutantId $lastControllerError")
            break
          }

      val timeStep =
          getCurrentTimeStep(runId, scenario.id, egoId, mutantId, scenario, ticks, egoManeuver)
              ?: break
      ticks += timeStep
      if (timeStep.collisionsInTick.isNotEmpty()) break
      if (horizonMillis != null && timeStep.tickTimeMillis >= horizonMillis) break
    }

    Simulation.close()

    var resultList: List<TimeStep> = ticks
    if (takeOnlyTicksAtXMillis != null) {
      resultList = ticks.filter { tick -> tick.tickTimeMillis % takeOnlyTicksAtXMillis == 0L }
    }
    if (maxLengthOfScenarioInSeconds != null) {
      resultList =
          resultList.takeWhile { tick ->
            tick.tickTimeMillis < (maxLengthOfScenarioInSeconds * 1_000L)
          }
    }

    return resultList
  }

  /**
   * Reloads a fresh simulation from the network/vType files and adds a single [routeId].
   *
   * Internal (not private): also used from
   * [tools.aqua.stars.coverage.significance.tickEvaluation.sumo.libSumo.replayFromTickForDuration],
   * the relocated old-pipeline-only extension function.
   *
   * @param writeFCDReplayFile Whether to additionally enable FCD (floating car data) trace output
   *   to `$FCD_DIR/$FCD_REPLAY_FILE_NAME` — see [runGeneratedScenario]'s matching parameter.
   */
  internal fun reloadSimulationWithRoute(routeId: String, writeFCDReplayFile: Boolean = false) {
    Simulation.preloadLibraries()

    val baseArgs =
        mutableListOf(
            "--net-file",
            netFilePath.toAbsolutePath().toString(),
            "--additional-files",
            vTypesFile.toAbsolutePath().toString(),
            "--insertion-checks",
            "none",
            "--route-steps",
            "0.0",
            "--step-length",
            "0.1",
            "--seed",
            "1",
            "--no-warnings",
            "--collision.action",
            "warn")
    if (writeFCDReplayFile) {
      baseArgs.add("--fcd-output")
      baseArgs.add(Path(FCD_DIR).toAbsolutePath().toString().plus("/$FCD_REPLAY_FILE_NAME"))
      baseArgs.add("--fcd-output.attributes")
      baseArgs.add("x,y,z,speed,acceleration")
    }

    Simulation.load(StringVector(baseArgs.toTypedArray()))

    Route.add(routeId, StringVector(routeEdges.toTypedArray())) // route add semantics
  }

  /**
   * One vehicle to be added ([addVehicles]) and force-placed ([forcePlaceVehicles]).
   *
   * Internal (not private): also used from
   * [tools.aqua.stars.coverage.significance.tickEvaluation.sumo.libSumo.replayFromTickForDuration],
   * the relocated old-pipeline-only extension function.
   *
   * @property speedMps Speed to insert the vehicle at (`vehicle.add`'s `departSpeed`) and to
   *   re-apply after force-placement (see [forcePlaceVehicles]) — the single speed value actually
   *   used for this vehicle.
   * @property maxSpeedMps The vehicle's own maximum speed, set after force-placement, or `null` to
   *   keep the vType's maximum speed.
   */
  internal data class PlacementSpec(
      val vehId: String,
      val typeId: String,
      val laneIndex: Int,
      val positionMeters: Double,
      val speedMps: Double,
      val maxSpeedMps: Double? = null,
  )

  /**
   * Placement of every vehicle of [scenario]. Vehicle ids are assigned per type label in row, lane
   * and position order; a recorded tick's vehicles are found under the same ids.
   *
   * Internal (not private): also used from
   * [tools.aqua.stars.coverage.significance.tickEvaluation.sumo.libSumo.replayFromTickForDuration]
   * to look up each background vehicle's own configured max speed (a recorded tick holds speeds but
   * not max speeds).
   */
  internal fun placementSpecsOf(scenario: ScenarioStartingConfigurationEntry): List<PlacementSpec> =
      scenario
          .toGeneratedScenario()
          .placements
          .sortedWith(compareBy({ it.row }, { it.lane }, { it.positionMeters }))
          .indexedByKey { it.type.idLabel }
          .map { (sp, indexWithinType) ->
            PlacementSpec(
                vehId = getVehicleId(sp.type.idLabel, indexWithinType),
                typeId = if (sp.type == GridVehicleType.EGO) MUTANT_TYPE_ID else sp.type.sumoId,
                laneIndex = sp.lane,
                positionMeters = sp.positionMeters.toDouble(),
                speedMps = sp.placementSpeedMps,
                maxSpeedMps = sp.maxSpeedMps,
            )
          }

  /**
   * Phase 1 of vehicle placement: `vehicle.add` for every [placements] entry. Must fully complete
   * before any [forcePlaceVehicles] call — interleaving add/moveTo per vehicle instead of doing all
   * adds first was observed to leave vehicleType parameters incorrectly applied.
   */
  internal fun addVehicles(placements: List<PlacementSpec>, routeId: String) {
    for (p in placements) {
      SumoVehicle.add(
          p.vehId,
          routeId,
          p.typeId,
          "0",
          p.laneIndex.toString(),
          p.positionMeters.toString(),
          p.speedMps.toString())
    }
  }

  /**
   * Phase 2 of vehicle placement: force-places every vehicle onto its exact lane/position, sets its
   * own maximum speed ([PlacementSpec.maxSpeedMps]) if given, then re-applies
   * [PlacementSpec.speedMps]. `vehicle.moveTo` resets whatever speed `vehicle.add`'s `departSpeed`
   * established at insertion, so without this explicit `vehicle.setSpeed` call every vehicle
   * silently ends up at SUMO's own default speed instead of the requested one.
   */
  internal fun forcePlaceVehicles(placements: List<PlacementSpec>) {
    for (p in placements) {
      SumoVehicle.moveTo(p.vehId, "highway_${p.laneIndex}", p.positionMeters)
      p.maxSpeedMps?.let { SumoVehicle.setMaxSpeed(p.vehId, it) }
      SumoVehicle.setSpeed(p.vehId, p.speedMps)
    }
  }

  private fun checkEgoExistence(egoId: String): Boolean {
    val vehIds = SumoVehicle.getIDList()
    return egoId in vehIds
  }

  internal fun getCurrentTimeStep(
      runId: Int,
      scenarioConfigId: Int?,
      egoId: String,
      mutantId: Int?,
      scenario: ScenarioStartingConfigurationEntry,
      ticks: List<TimeStep> = emptyList(),
      egoManeuver: MutantManeuver?,
      // Reload-relative Simulation.getTime() always restarts at 0, so a replay anchored to a
      // recorded tick (e.g. replayFromTickForDuration's startTick) must add that tick's real
      // timestamp back in to produce tickTimeMillis values comparable to the original recording.
      baseTickMillis: Long = 0,
  ): TimeStep? {
    val simTimeSeconds = Simulation.getTime()
    val tickTimeMillis = baseTickMillis + (simTimeSeconds * 1000.0).toLong()

    val vehIds = SumoVehicle.getIDList()
    val vehiclesInTick = ArrayList<Vehicle>(vehIds.size)

    for (vehId in vehIds) {
      val laneId = SumoVehicle.getLaneID(vehId)
      val lane = laneById[laneId] ?: error("Unknown lane $laneId")

      // A vehicle with its own maximum speed (see forcePlaceVehicles) runs on a vehicle-specific
      // copy of its vType, which SUMO names "<vType>@<vehicle>".
      val typeId = SumoVehicle.getTypeID(vehId).substringBefore('@')
      val rawVType =
          if (typeId.lowercase().contains("mutant")) {
            vehicleTypesById["ego"] ?: error("Unknown vehicle type $typeId")
          } else {
            vehicleTypesById[typeId] ?: error("Unknown vehicle type $typeId")
          }

      // vType wrapper (parsed from vTypes.add.xml)
      val vehicleType = VehicleType(rawVType)

      // Simulation-derived values
      val speedMs = SumoVehicle.getSpeed(vehId).toFloat()
      val frontPos = SumoVehicle.getLanePosition(vehId).toFloat()

      // Prefer acceleration from libsumo; fall back to finite-difference if bindings don’t expose
      // it.
      val accelMs2: Float =
          runCatching { SumoVehicle.getAcceleration(vehId).toFloat() }
              .getOrElse {
                // Fallback: a = Δv / Δt using previous tick (ticks already passed into
                // getCurrentTimeStep)
                val prev = ticks.lastOrNull()?.vehiclesInTick?.firstOrNull { it.vehicleId == vehId }

                if (prev == null) 0.0f
                else {
                  val dtSeconds = (stepLength).toFloat().coerceAtLeast(1e-6f)
                  (speedMs - prev.speedMetersPerSecond) / dtSeconds
                }
              }

      // Take SUMO default values for decel/emergency decel
      // https://sumo.dlr.de/docs/Definition_of_Vehicles%2C_Vehicle_Types%2C_and_Routes.html#available_vtype_attributes
      val decelMs2 = 4.5f
      val emergencyDecelMs2 = 9.0f

      // Get length of Vehicle for back bumper position
      val lengthMeters: Float =
          runCatching { SumoVehicle.getLength(vehId).toFloat() }.getOrElse { 0.0f }

      val backPos = frontPos - lengthMeters

      vehiclesInTick +=
          Vehicle(
              vehicleId = vehId,
              vehicleType = vehicleType,
              currentLane = lane,
              currentEdge = lane.parentEdge,
              positionOnLaneMeters = frontPos, // keep existing semantics (front bumper)
              speedMetersPerSecond = speedMs,
              accelerationMetersPerSecondSquared = accelMs2,
              frontBumperPositionOnLaneMeters = frontPos,
              backBumperPositionOnLaneMeters = backPos,
              decelMetersPerSecondSquared = decelMs2,
              emergencyDecelMetersPerSecondSquared = emergencyDecelMs2,
          )
    }

    val ego = vehiclesInTick.firstOrNull { it.vehicleId == egoId }
    if (simTimeSeconds == 0.1 && ego == null) {
      error("Ego did not spawn at first tick")
    }
    if (ego == null) {
      // Early return: Ego left the simulation
      return null
    }

    val surroundingDistances = sampleEgoSurroundingDistances(egoId)

    val collisionsInTick = ArrayList<CollisionEvent>()
    for (collision in Simulation.getCollisions()) {
      val laneId = collision.lane ?: ""
      val lane = laneById[laneId] ?: error("Unknown lane $laneId")
      val colliderId = collision.collider ?: ""
      val victimId = collision.victim ?: ""

      val collider =
          vehiclesInTick.firstOrNull { it.vehicleId == colliderId }
              ?: error("Unknown collider $colliderId")
      val victim =
          vehiclesInTick.firstOrNull { it.vehicleId == victimId }
              ?: error("Unknown victim $victimId")

      collisionsInTick +=
          CollisionEvent(
              collisionTimeSeconds = simTimeSeconds.toFloat(),
              lane = lane,
              edge = lane.parentEdge,
              positionOnLaneMeters = collision.pos.toFloat(),
              colliderVehicle = collider,
              victimVehicle = victim,
              collisionType = collision.type ?: "",
              rawAttributes = emptyMap())
    }

    checkNotNull(scenarioConfigId)
    return TimeStep(
        runId = runId,
        identifier = "${scenario.id}#${ticks.size}",
        scenarioConfigId = scenarioConfigId,
        sourceIdentifier = scenario.humanReadableScenarioId,
        tickTimeMillis = tickTimeMillis,
        vehiclesInTick = vehiclesInTick,
        collisionsInTick = collisionsInTick,
        mutantId = mutantId,
        ego = ego,
        egoManeuver = egoManeuver,
        egoSurroundingVehicleDistances = surroundingDistances)
  }
}
